package com.scaleguard.server.licencing.licensing;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.BadPaddingException;
import javax.crypto.Cipher;
import javax.crypto.IllegalBlockSizeException;
import javax.crypto.NoSuchPaddingException;
import java.io.*;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.net.UnknownHostException;
import java.security.*;
import java.security.spec.EncodedKeySpec;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.stream.Collectors;

public class LicenceUtil {

    private LicenceUtil(){}

    private static final Logger LOGGER
            = LoggerFactory.getLogger(LicenceUtil.class);

    private static String macAddress =null;

    public static final  String APP_ROOT;

    static {
        APP_ROOT = System.getProperty("appRoot","")+"/";
    }

    private static String tempDir;
    private static String confDir;

    /**
     * ~/.scaleguard/{@code name}, where everything ScaleGuard keeps lives. Earlier versions kept some files (certificates,
     * ACME keys, the SSH host key) in the working folder: one left there is copied over the first time, so nothing is lost
     * when ScaleGuard was started from another folder.
     */
    public static java.io.File homeFile(String name) {
        return homeFile(new java.io.File(dataDir()), new java.io.File(System.getProperty("user.dir")), name);
    }

    static java.io.File homeFile(java.io.File home, java.io.File workdir, String name) {
        java.io.File target = new java.io.File(home, name), legacy = new java.io.File(workdir, name);
        try {
            if (!target.exists() && legacy.exists() && !legacy.getCanonicalFile().equals(target.getCanonicalFile())) {
                java.nio.file.Path from = legacy.toPath(), to = target.toPath();
                try (java.util.stream.Stream<java.nio.file.Path> all = java.nio.file.Files.walk(from)) {
                    for (java.nio.file.Path f : (Iterable<java.nio.file.Path>) all::iterator) {
                        java.nio.file.Path t = to.resolve(from.relativize(f).toString());
                        if (java.nio.file.Files.isDirectory(f)) java.nio.file.Files.createDirectories(t);
                        else { java.nio.file.Files.createDirectories(t.getParent()); java.nio.file.Files.copy(f, t); }
                    }
                }
                LOGGER.info("Copied {} to {}", legacy.getAbsolutePath(), target.getAbsolutePath());
            }
        } catch (java.io.IOException e) {
            LOGGER.warn("Couldn't copy {} to {}: {}", legacy.getAbsolutePath(), target.getAbsolutePath(), e.toString());
        }
        return target;
    }

    public static String dataDir(){
        if(tempDir ==null) {
            String home = System.getProperty("user.home");
            tempDir = home + "/.scaleguard";
            try {
                new File(tempDir).mkdirs();
            } catch (Exception e) {
                LOGGER.debug("folder exist {}",tempDir);
            }
        }
       return tempDir;
    }

    public static String getConfDir(){
        if(confDir ==null) {
            String home = System.getProperty("user.home");
            confDir = home + "/.scaleguard/conf";
            try {
                File conf= new File(confDir);
                if(!conf.exists()) {
                    new File(confDir).mkdirs();
                }
            } catch (Exception e) {
                LOGGER.debug("folder exist {}",confDir);
            }
        }
        return confDir;
    }

    public static void copyFile(String sourceLocation , String targetLocation)throws IOException {
        copyFile(new File(sourceLocation),new File(targetLocation));
    }
    public static void copyFile(File sourceLocation , File targetLocation)
            throws IOException {

            if(!targetLocation.exists()) {

                try{
                    new File(targetLocation.getParent()).mkdirs();
                }catch (Exception e){

                    LOGGER.error("targetLocation creation failed ",e);
                }
                try(InputStream in = new FileInputStream(sourceLocation);
                    OutputStream out = new FileOutputStream(targetLocation)) {
                    // Copy the bits from instream to outstream
                    byte[] buf = new byte[1024];
                    int len;
                    while ((len = in.read(buf)) > 0) {
                        out.write(buf, 0, len);
                    }
                }
            }

    }

    public static String generateHash(String key) throws NoSuchAlgorithmException {
        MessageDigest md = MessageDigest.getInstance("MD5");
        byte[] messageDigest = md.digest(key.getBytes());
        BigInteger no = new BigInteger(1, messageDigest);
        StringBuilder hashtext = new StringBuilder(no.toString(16));
        while (hashtext.length() < 32) {
            hashtext.append("0");
        }
        return hashtext.toString();
    }
    public static PrivateKey loadPrivateKey(String keyName)  {
        // reading from resource folder
        String filePath=APP_ROOT+keyName + ".priv";
        return loadPrivateKeyFromPath(filePath);
    }

    public static PrivateKey loadPrivateKeyFromPath(String filePath)  {
        try(FileInputStream fis=new FileInputStream(filePath)){
            byte[] privateKeyBytes = fis.readAllBytes();
            KeyFactory privateKeyFactory = KeyFactory.getInstance("RSA");
            EncodedKeySpec privateKeySpec = new PKCS8EncodedKeySpec(privateKeyBytes);
            return privateKeyFactory.generatePrivate(privateKeySpec);
        }catch (Exception e){
            throw new IllegalStateException(filePath);
        }
    }

    public static PublicKey loadPublicKey(String keyName) throws IOException, NoSuchAlgorithmException, InvalidKeySpecException {
        String filePath=APP_ROOT+keyName+".pub";
        return loadPublicKeyFromPath(filePath);
    }

    public static PublicKey loadPublicKeyFromPath(String filePath) throws IOException, NoSuchAlgorithmException, InvalidKeySpecException {
        try(FileInputStream fis=new FileInputStream(filePath)) {
            byte[] privateKeyBytes = fis.readAllBytes();
            KeyFactory privateKeyFactory = KeyFactory.getInstance("RSA");
            EncodedKeySpec publicKeySpec = new X509EncodedKeySpec(privateKeyBytes);
            return privateKeyFactory.generatePublic(publicKeySpec);
        }
    }
    public static String encryptWithPublicKey(PublicKey publicKey,String instring) throws  NoSuchAlgorithmException, NoSuchPaddingException, InvalidKeyException, IllegalBlockSizeException, BadPaddingException {
        Cipher encryptCipher = Cipher.getInstance("RSA");
        encryptCipher.init(Cipher.ENCRYPT_MODE, publicKey);
        return Base64.getEncoder().encodeToString(encryptCipher.doFinal(instring.getBytes()));
    }

    public static String decryptWithPrivateKey(PrivateKey publicKey,String instring) throws  NoSuchAlgorithmException, NoSuchPaddingException, InvalidKeyException, IllegalBlockSizeException, BadPaddingException {
        Cipher encryptCipher = Cipher.getInstance("RSA");
        encryptCipher.init(Cipher.DECRYPT_MODE, publicKey);
        return new String(encryptCipher.doFinal(Base64.getDecoder().decode(instring)));
    }

    public static String getMACId() throws SocketException, UnknownHostException {
        if(macAddress!=null){
            return macAddress;
        }

        File f = Arrays.stream(new File(LicenceUtil.dataDir()).listFiles(s->s.getName().endsWith(".priv"))).findFirst().orElse(null);
        if(f!=null){
            macAddress = f.getName().split("[.]")[0];
            return macAddress;
        }


        List<NetworkInterface> nil = NetworkInterface.networkInterfaces().collect(Collectors.toList());

        for(NetworkInterface ni:nil) {
            byte[] hardwareAddress = ni.getHardwareAddress();
            if(hardwareAddress!=null) {
                String ra = getResolvedAddress(hardwareAddress);
                if(LOGGER.isInfoEnabled()) {
                    LOGGER.info(ni.getName() + ",path=>" + LicenceUtil.dataDir() + "/" + ra.replace(":", "") + ".priv");
                }
                if(new File(LicenceUtil.dataDir()+"/"+ra.replace(":","")+".priv").exists()){
                    macAddress=ra;
                    return macAddress;
                }
            }
        }

        InetAddress localHost = InetAddress.getLocalHost();
        NetworkInterface networkInterface  = NetworkInterface.getByInetAddress(localHost);
        byte[] macAddressBytes = networkInterface.getHardwareAddress();
        if(macAddressBytes!=null){
            macAddress = getResolvedAddress(macAddressBytes);
            return macAddress;
        }

        for(NetworkInterface ni:nil) {
            byte[] hardwareAddress = ni.getHardwareAddress();
            if(hardwareAddress!=null) {
                macAddress = getResolvedAddress(hardwareAddress);
                return macAddress;
            }
        }
        return null;
    }
    public static String getResolvedAddress(byte[] hardwareAddress){
        String[] hexadecimal = new String[hardwareAddress.length];
        for (int i = 0; i < hardwareAddress.length; i++) {
            hexadecimal[i] = String.format("%02X", hardwareAddress[i]);
        }
        return String.join(":", hexadecimal).toLowerCase();
    }

}
