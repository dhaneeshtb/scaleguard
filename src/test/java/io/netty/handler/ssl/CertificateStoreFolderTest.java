package io.netty.handler.ssl;

import io.netty.handler.ssl.util.SelfSignedCertificate;
import org.junit.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.Assert.*;

/** A certificate saved only in its certs/<id> folder (SQLite installs before the fix) still loads. */
public class CertificateStoreFolderTest {

    @Test
    public void loadsACertificateFromItsFolder() throws Exception {
        java.lang.reflect.Field f = Class.forName("org.shredzone.acme4j.AcmeFileUtils").getDeclaredField("CERTS_PATH");
        f.setAccessible(true);
        Path dir = Path.of((String) f.get(null), UUID.randomUUID().toString());
        SelfSignedCertificate ssc = new SelfSignedCertificate("hub.example.test");
        try {
            Files.createDirectories(dir);
            Files.copy(ssc.certificate().toPath(), dir.resolve("server.crt"));
            Files.copy(ssc.privateKey().toPath(), dir.resolve("private.key"));
            String id = dir.getFileName().toString();

            CertificateStore.CertificateInfo c = CertificateStore.loadFromDB(id);
            assertNotNull("read from the folder", c);
            assertEquals("CN=hub.example.test", c.getKeyCertChain()[0].getSubjectX500Principal().getName());
            assertNotNull(c.getKey());
            assertNotNull("and copied into the certificate store", com.scaleguard.server.db.FileStorage.retrieveFileAsString(id, "server.crt"));
            assertNull("nothing issued: nothing loaded", CertificateStore.loadFromDB(UUID.randomUUID().toString()));
        } finally {
            ssc.delete();
            try (var s = Files.walk(dir)) { s.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete()); }
        }
    }
}
