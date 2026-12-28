package com.scaleguard.server.cluster;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

public class ConfigBackupTest {

    private static byte[] zip(String... nameThenBody) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(out)) {
            for (int i = 0; i < nameThenBody.length; i += 2) {
                z.putNextEntry(new ZipEntry(nameThenBody[i]));
                z.write(nameThenBody[i + 1].getBytes(StandardCharsets.UTF_8));
                z.closeEntry();
            }
        }
        return out.toByteArray();
    }

    private static void refused(byte[] data, String because) throws Exception {
        try {
            ConfigBackup.parse(data);
            fail("accepted a backup that should be refused: " + because);
        } catch (IllegalArgumentException e) {
            assertTrue(because + " -> " + e.getMessage(), e.getMessage() != null && !e.getMessage().isBlank());
        }
    }

    @Test
    public void refusesFilesOutsideTheCertificateFolder() throws Exception {
        String manifest = "{\"format\":1}";
        refused(zip("manifest.json", manifest, "files/certs/../../.ssh/authorized_keys", "x"), "path escaping certs/");
        refused(zip("manifest.json", manifest, "files/../scaleguard.env", "x"), "path escaping files/");
        refused(zip("manifest.json", manifest, "/etc/passwd", "x"), "absolute path");
        refused(zip("manifest.json", manifest, "files/scaleguard.env", "x"), "a file that isn't a certificate or ACME key");
    }

    @Test
    public void refusesWhatIsntABackup() throws Exception {
        refused(zip("tables/x.json", "[]"), "no manifest");
        refused(zip("manifest.json", "{\"format\":99}"), "a newer format");
        refused("not a zip at all".getBytes(StandardCharsets.UTF_8), "not a zip");
        refused(zip("manifest.json", "{\"format\":1}"), "no configuration");
    }
}
