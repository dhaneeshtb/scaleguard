package io.netty.handler.ssl;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scaleguard.exceptions.GenericServerProcessingException;
import com.scaleguard.server.db.FileStorage;
import org.shredzone.acme4j.AcmeUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.StringBufferInputStream;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.*;

public class CertificateStore {

    private static final Logger LOGGER = LoggerFactory.getLogger(CertificateStore.class);

    private static final ObjectMapper mapper = new ObjectMapper();

    public static class CertificateInfo {
        X509Certificate[] keyCertChain;

        private String id;

        public String getId() {
            return id;
        }

        public void setId(String id) {
            this.id = id;
        }

        public X509Certificate[] getKeyCertChain() {
            return keyCertChain;
        }
        public void setKeyCertChain(X509Certificate[] keyCertChain) {
            this.keyCertChain = keyCertChain;
        }
        public PrivateKey getKey() {
            return key;
        }

        public void setKey(PrivateKey key) {
            this.key = key;
        }
        PrivateKey key;
        CertificateInfo(X509Certificate[] keyCertChain, PrivateKey key) {
            this.keyCertChain = keyCertChain;
            this.key = key;
        }
    }
    // Swapped whole on reload so TLS handshakes never see a half-loaded store.
    private static volatile Map<String, CertificateInfo> certificateMap = java.util.Collections.synchronizedMap(new HashMap<>());
    private static volatile Map<String, CertificateInfo> wildcardCertsMap = java.util.Collections.synchronizedMap(new HashMap<>());

    static{
        java.security.Security.addProvider(
                new org.bouncycastle.jce.provider.BouncyCastleProvider()
        );
        loadAllCerts();
    }
    /** Some loaded certificate, for clients that send no SNI name; null when none is loaded. */
    public static CertificateInfo any() {
        Map<String, CertificateInfo> m = certificateMap;
        synchronized (m) {
            for (CertificateInfo c : m.values()) if (c != null && c.getKey() != null) return c;
        }
        return null;
    }

    public static CertificateInfo get(String alias) {
        if (certificateMap.containsKey(alias)) {
            return certificateMap.get(alias);
        }
        CertificateInfo wCert = getWildcardCheck(alias);
        if(wCert!=null){
            return wCert;
        }
        load(alias);
        return certificateMap.get(alias);
    }

    private static CertificateInfo getWildcardCheck(String alias){
        int dot=alias.indexOf('.');
        return dot<0?null:wildcardCertsMap.get(alias.substring(dot));     // no wildcard covers a name like "localhost"
    }

    public static void loadAllCerts(){
        long startTime = System.currentTimeMillis();
        try {
            // Build the new maps aside and swap them in at the end
            Map<String, CertificateInfo> certificateMap = java.util.Collections.synchronizedMap(new HashMap<>());
            Map<String, CertificateInfo> wildcardCertsMap = java.util.Collections.synchronizedMap(new HashMap<>());

            Set<String> certificateIds = AcmeUtils.listCertificateIds();
            LOGGER.info("Loading {} certificates...", certificateIds.size());

            List<JsonNode> certNodes = new ArrayList<>();
            for (String id : certificateIds) {
                try {
                    certNodes.add(AcmeUtils.readCachedCertificate(id));
                } catch (IOException e) {
                    LOGGER.warn("Failed to read certificate metadata for id={}", id, e);
                }
            }

            for (JsonNode s : certNodes) {
                String id = s.get("id").asText();
                CertificateInfo cinfo = loadFromDB(id);
                if (cinfo != null) {
                    cinfo.setId(id);
                    try {
                        JsonNode node = mapper.readTree(s.get("json").asText());
                        node.get("identifiers").forEach(ident -> {
                            String domainName = ident.get("value").asText();
                            certificateMap.put(domainName, cinfo);
                            if (domainName.startsWith("*.")) {
                                String wDomain = domainName.split("[*]")[1];
                                wildcardCertsMap.put(wDomain, cinfo);
                            }
                            LOGGER.info("Loaded certificate => {} ", domainName);
                        });
                    } catch (IOException e) {
                        LOGGER.warn("Failed to parse cert json for id={}", id, e);
                    }
                } else {
                    LOGGER.info("Certificate not loaded yet for => {} ", id);
                }
            }

            CertificateStore.certificateMap = certificateMap;
            CertificateStore.wildcardCertsMap = wildcardCertsMap;
            long elapsed = System.currentTimeMillis() - startTime;
            LOGGER.info("Loaded {} certificates in {}ms", certificateMap.size(), elapsed);

        } catch (Exception e) {
            throw new GenericServerProcessingException(e);
        }
    }

    public static void main(String[] args) {

        loadAllCerts();

     //   loadFromPath("certs");
    }

    public static void load(String alias) {
		CertificateInfo info =loadFromDB(alias);
        certificateMap.put(alias,info );

	}



    public static CertificateInfo loadFromDB(String path) {
        String crtFileData = FileStorage.retrieveFileAsString(path,"server.crt");
        String keyFileData = FileStorage.retrieveFileAsString(path,"private.key");
        if (crtFileData == null || keyFileData == null) {
            // issued before certificates were also written to cert_files: read the certs/<id> folder they were saved in
            try {
                JsonNode c = AcmeUtils.readCertificate(path);
                if (c.hasNonNull("certificate") && c.hasNonNull("privateKey")) {
                    crtFileData = c.get("certificate").asText();
                    keyFileData = c.get("privateKey").asText();
                    FileStorage.storeFileAsString(path, "private.key", keyFileData);
                    FileStorage.storeFileAsString(path, "server.crt", crtFileData);
                    LOGGER.info("Certificate {} copied from its folder into the certificate store", path);
                }
            } catch (Exception e) {
                // not issued yet
            }
        }
        if(keyFileData!=null && crtFileData!=null) {
            X509Certificate[] keyCertChain = null;
            try {
                keyCertChain = SslContext.toX509Certificates(new StringBufferInputStream(crtFileData));
            } catch (Exception e) {
                e.printStackTrace();
            }
            PrivateKey key = null;
            try {
                key = SslContext.toPrivateKey(new StringBufferInputStream(keyFileData), null);
            } catch (Exception e) {
                e.printStackTrace();
            }
            if (keyCertChain != null && keyCertChain.length > 0 && org.shredzone.acme4j.LeakedKeys.contains(keyCertChain[0].getPublicKey()))
                LOGGER.warn("Certificate {} uses a private key that was once public in ScaleGuard's git history: renew it on the Certificates page", path);
            return new CertificateInfo(keyCertChain, key);
        }else{
            return null;
        }

    }
}