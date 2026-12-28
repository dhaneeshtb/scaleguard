package com.scaleguard.server.system;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.certificates.CertificatesRoute;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import io.netty.handler.ssl.CertificateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.scaleguard.server.concurrent.VirtualThreads;

import java.net.InetAddress;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public class SystemAdapter {

    private static final Logger LOG = LoggerFactory.getLogger(SystemAdapter.class);
    public static SystemProperty configure(JsonNode node,boolean failOnError) throws Exception {
        String d = node.get("hostName").asText();
        String id = node.has("id")?node.get("id").asText():null;
        if (d.isBlank()) throw new IllegalArgumentException("hostName is required");
        if (node.has("autoCertificates")) saveProperty(AUTO_CERTIFICATES, String.valueOf(node.get("autoCertificates").asBoolean(true)));   // before configure(), which may order
        return configure(d,id,failOnError);
    }

    private static final String AUTO_CERTIFICATES = "autoCertificates";

    /** Whether the system hostname's certificate is requested and renewed automatically: on unless switched off. */
    public static boolean autoCertificates() {
        return autoCertificates(SystemPropertyDB.getInstance().readAll());
    }

    static boolean autoCertificates(List<SystemProperty> all) {
        return all.stream().noneMatch(p -> AUTO_CERTIFICATES.equals(p.getId()) && "false".equalsIgnoreCase(p.getValue()));
    }

    private static void saveProperty(String name, String value) throws Exception {
        boolean exists = SystemPropertyDB.getInstance().readAll().stream().anyMatch(r -> name.equalsIgnoreCase(r.getId()));
        SystemProperty sp = new SystemProperty();
        sp.setName(name);
        sp.setValue(value);
        sp.setGroupname("system");
        sp.setId(name);
        sp.setMts(System.currentTimeMillis());
        sp.setUts(System.currentTimeMillis());
        if (exists) SystemPropertyDB.getInstance().edit(sp);
        else SystemPropertyDB.getInstance().create(sp);
    }



    private static SystemProperty getHostNameProperty(){
       return SystemPropertyDB.getInstance().readAll().stream().filter(s->s.getName().equalsIgnoreCase("hostName")).findFirst().orElse(null);
    }
    public static boolean checkConfiguration(String hostName) throws Exception {
       CertificateStore.CertificateInfo certInfo =  CertificateStore.get(hostName);
       if(certInfo==null){
           LOG.warn("Certificate not found for: {}", hostName);
           return false;
       }
       LOG.debug("Certificate found for: {}", certInfo.getId());
       SystemProperty sp = getHostNameProperty();
       if(certInfo!=null && sp!=null){
           LOG.debug("System Property Configuration found for hostName: {}", sp.getValue());
           if(!sp.getValue().equalsIgnoreCase(hostName)){
               LOG.info("Reconfiguration needed for: {}", hostName);
               return false;
           }else{
               return true;
           }
       }
       return false;
    }
    public static SystemProperty configure(String d) throws Exception {
        boolean isMapped =  SystemManager.isSystemMapped(d);
        if(!isMapped){
           throw new RuntimeException("Scalegurad server not mapped to "+d);
        }

        if(!checkConfiguration(d)) {
            return configure(d, Optional.ofNullable(getHostNameProperty()).map(s -> s.getId()).orElse(null), true);
        }else {
            return getHostNameProperty();
        }
    }
    /**
     * Saves the system hostname. The certificate is requested when the name points at this server; when it doesn't yet
     * (no DNS record, or it points elsewhere) the name is still saved unless {@code failOnError}, and {@link #startWatcher}
     * requests the certificate once DNS is right.
     */
    public static SystemProperty configure(String d,String id,boolean failOnError) throws Exception {
        d = d == null ? "" : d.trim();
        if (d.isEmpty()) throw new IllegalArgumentException("hostName is required");
        SystemProperty before = getHostNameProperty();
        String oldName = before == null ? null : before.getValue();
        String oldCertificate = hostCertificateId();   // read before check() may order the new name's certificate
        Map<String, Object> status = check(d, true);
        if (failOnError && !Boolean.TRUE.equals(status.get("pointsHere"))) {
            throw new RuntimeException("hostName " + d + "  is not mapped to scaleguard");
        }

        SystemProperty sp = new SystemProperty();
        sp.setName("hostName");
        sp.setValue(d);
        sp.setGroupname("system");
        sp.setId("hostName");
        sp.setMts(System.currentTimeMillis());
        sp.setUts(System.currentTimeMillis());
        if (before != null) {   // by what is stored, not the id the caller sent
            SystemPropertyDB.getInstance().edit(sp);
        } else
            SystemPropertyDB.getInstance().create(sp);
        if (oldName != null && !oldName.isBlank() && !oldName.equalsIgnoreCase(d)) {
            LOG.info("System hostname changed from {} to {}", oldName, d);
            retireCertificate(oldName, oldCertificate);
        }
        return sp;
    }

    /** The id of the certificate ordered for the system hostname, or null. */
    public static String hostCertificateId() {
        return SystemPropertyDB.getInstance().readAll().stream().filter(r -> "hostCertificate".equalsIgnoreCase(r.getId()))
                .map(SystemProperty::getValue).findFirst().orElse(null);
    }

    /**
     * After a hostname change, deletes the certificate that was ordered for the old name, so it isn't served or renewed
     * (renewals would fail once the old name's DNS is gone). Kept when a route still serves the old name, or when the
     * old name is covered by another certificate (a wildcard, or one a route ordered).
     */
    static void retireCertificate(String oldName, String certificateId) {
        if (certificateId == null) return;
        try {
            CertificateStore.CertificateInfo c = CertificateStore.get(oldName);
            if (c == null || !certificateId.equals(c.getId())) return;
            boolean routed = com.scaleguard.server.http.router.RouteTable.getInstance().getSourceSystsems().stream()
                    .anyMatch(r -> oldName.equalsIgnoreCase(r.getHost()));
            if (routed) {
                LOG.info("Keeping the certificate for {}: a route still serves it", oldName);
                return;
            }
            CertificatesRoute.getCm().delete(certificateId);
            LOG.info("Deleted the certificate for the old system hostname {} ({})", oldName, certificateId);
        } catch (Exception e) {
            LOG.warn("Couldn't delete the old system hostname's certificate {} for {}", certificateId, oldName, e);
        }
    }

    /** The saved system hostname, or null. */
    public static String savedHostName() {
        SystemProperty sp = getHostNameProperty();
        return sp == null || sp.getValue() == null || sp.getValue().isBlank() ? null : sp.getValue();
    }

    // ------------------------------------------------------------------ hostname status

    private static volatile Map<String, Object> lastStatus;

    /**
     * The saved hostname's status: rechecked now when {@code recheck} (DNS lookup, maybe a certificate request: slow),
     * else the last check's result, never blocking (null until the first check, or when no hostname is saved).
     */
    public static Map<String, Object> status(boolean recheck) {
        SystemProperty sp = getHostNameProperty();
        if (sp == null || sp.getValue() == null || sp.getValue().isBlank()) return null;
        if (recheck) return check(sp.getValue(), true);
        Map<String, Object> s = lastStatus;
        return s != null && sp.getValue().equals(s.get("hostName")) ? s : null;
    }

    /** Why {@code d} can't get a certificate from this server because of its DNS, or null when it points here. */
    public static String dnsProblem(String d) {
        String ip = null;
        try {
            ip = InetAddress.getByName(d).getHostAddress();
        } catch (Exception e) {
            // doesn't resolve
        }
        return dnsProblem(d, ip, SystemManager.readNetworks(), ip != null && SystemManager.pointsHere(d, ip));
    }

    static String dnsProblem(String d, String ip, List<String> ips, boolean here) {
        String where = ips.isEmpty() ? "this server's public IP" : String.join(" or ", ips);
        if (ip == null) return d + " doesn't resolve yet: add a DNS A record for it pointing to " + where + ".";
        if (here) return null;
        return ips.isEmpty()
                ? d + " points to " + ip + ", but http://" + d + "/ didn't reach this server. If " + ip + " is this server's public IP"
                  + " (cloud servers behind NAT, such as on Oracle Cloud or AWS, only see a private address), open port 80 to the internet"
                  + " in the cloud firewall (security list or security group) and in the server's own firewall."
                : d + " points to " + ip + ", not to this server (" + where + "), and http://" + d + "/ didn't reach it.";
    }

    /**
     * Resolves the hostname and, when it points at this server and has no certificate yet, requests one (if {@code order}
     * and automatic certificates are on; when they are off, a missing certificate is the admin's choice, not a problem).
     * Never throws: what is missing goes in "message".
     */
    public static synchronized Map<String, Object> check(String d, boolean order) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("hostName", d);
        s.put("checkedAt", System.currentTimeMillis());
        List<String> ips = SystemManager.readNetworks();
        s.put("serverIps", ips);
        String ip = null;
        try {
            ip = InetAddress.getByName(d).getHostAddress();
        } catch (Exception e) {
            LOG.warn("System hostname {} doesn't resolve yet: {}", d, e.getMessage());
        }
        boolean here = SystemManager.pointsHere(d, ip);
        s.put("resolves", ip != null);
        s.put("ip", ip);
        s.put("pointsHere", here);
        String problem = null;
        boolean cert = hasCertificate(d);
        boolean auto = autoCertificates();
        s.put("autoCertificates", auto);
        if (here && !cert && order && auto && !"localhost".equalsIgnoreCase(d)) {
            try {
                orderHostCertificate(d);
            } catch (Exception e) {
                LOG.warn("Certificate request for {} failed", d, e);
                problem = "The certificate request for " + d + " failed: " + e.getMessage();
            }
            cert = hasCertificate(d);
        }
        s.put("certificate", cert);
        String dns = dnsProblem(d, ip, ips, here);
        if (dns != null) problem = dns;
        else if (!cert && auto && problem == null) problem = "No certificate for " + d + " yet.";
        s.put("ok", here && (cert || !auto));
        s.put("message", problem != null ? problem : d + " points to this server" + (cert ? " and has a certificate." : "; automatic certificates are off."));
        lastStatus = s;
        return s;
    }

    private static boolean hasCertificate(String d) {
        if (!d.contains(".")) return false;     // CertificateStore's wildcard lookup needs a dot
        try {
            return CertificateStore.get(d) != null;
        } catch (Exception e) {
            return false;
        }
    }

    private static void orderHostCertificate(String d) throws Exception {
        String certificateId = UUID.randomUUID().toString();
        CertificatesRoute.getCm().orderCertificate(List.of(d), certificateId);
        CertificatesRoute.getCm().verifyOrder(certificateId, "http");
        saveProperty("hostCertificate", certificateId);
    }

    /** Right after startup, then every 30 minutes: recheck the saved hostname and request its certificate once DNS is right. */
    public static void startWatcher() {
        long every = Long.getLong("scaleguard.hostnameCheckMinutes", 30) * 60_000L;
        VirtualThreads.submit("sg-hostname-watch", () -> {
            long wait = 5_000L;
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                wait = every;
                try {
                    Map<String, Object> s = lastStatus;
                    if (s != null && Boolean.TRUE.equals(s.get("ok"))) {
                        SystemProperty sp = getHostNameProperty();
                        if (sp != null && sp.getValue().equals(s.get("hostName"))) continue;   // already fine
                    }
                    status(true);
                } catch (Exception e) {
                    LOG.warn("Hostname check failed", e);
                }
            }
        });
    }
}
