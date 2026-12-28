package com.scaleguard.server.licencing.licensing;

import org.junit.Test;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

/** Files earlier versions kept in the working folder move to ~/.scaleguard without losing anything. */
public class HomeFileTest {

    @Test
    public void copiesLegacyFilesAndFoldersOnceAndNeverOverwrites() throws Exception {
        Path root = Files.createTempDirectory("sg-home");
        File home = root.resolve(".scaleguard").toFile(), work = root.resolve("work").toFile();
        home.mkdirs();
        Files.createDirectories(work.toPath().resolve("certs/abc"));
        Files.writeString(work.toPath().resolve("certs/abc/server.crt"), "CERT");
        Files.writeString(work.toPath().resolve("user.key"), "OLD KEY");

        File certs = LicenceUtil.homeFile(home, work, "certs");
        assertEquals(new File(home, "certs"), certs);
        assertEquals("CERT", Files.readString(certs.toPath().resolve("abc/server.crt")));

        Files.writeString(home.toPath().resolve("domain.key"), "CURRENT");
        Files.writeString(work.toPath().resolve("domain.key"), "STALE");
        assertEquals("an existing file wins", "CURRENT", Files.readString(LicenceUtil.homeFile(home, work, "domain.key").toPath()));

        assertEquals("OLD KEY", Files.readString(LicenceUtil.homeFile(home, work, "user.key").toPath()));
        assertFalse("nothing to copy: nothing created", LicenceUtil.homeFile(home, work, "hostkey.ser").exists());
        assertEquals("started from ~/.scaleguard itself", new File(home, "user.key"), LicenceUtil.homeFile(home, home, "user.key"));
    }
}
