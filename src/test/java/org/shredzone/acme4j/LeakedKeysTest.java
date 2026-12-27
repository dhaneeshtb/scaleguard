package org.shredzone.acme4j;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import java.io.File;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import static org.junit.Assert.*;

public class LeakedKeysTest {
    @Rule public TemporaryFolder dir = new TemporaryFolder();

    // the public halves only
    static final String USER = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAizXr/tewFjlUnfXciiHBsFQuTB1lpWzukH25RyzUuBBljdHbnRiV0uwLf+rUiq6yXq9XI9mJnkk7dSptPIZcqTJDbkhjl0d7tUnpooZ1A7oI86ZQsZ+hnTVtvImca9Fa/HkANcu6xYYJhJMyk9d/954G3ypEuDy1qScjo35OhyLe5e1wyT4i55uLEjDWmtffehEwMo++8tJzF6/XGHcK1msMqQtjP+oEUgCQhWlY8OGz/1mYgnIXeqbIvyV83Tv5W7ayiYKJbAnyyxC/utx+OE0Y/CbDdf6C1wi14wFTk2fZONt6iwZojDr4IYPQsGClGB+WjVj6ey3oykBCbG/hpQIDAQAB";
    static final String DOMAIN = "MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAy9CaeHmXIJWeOFp6LDW/+/n5YIMs2nO2Xl+nbEYzercPoQrVXG3wLi8WBeLVh5UUFvRpfAgY5Y1jFOAXVJBTTKGiyAuwzvdpGGHvEhHy9b8oGdlch5nT/qMW9AM7eW1NUdbomP5JLWniO/SNeQK4pxzYBrfHDbN9JJ22N0bsvvtcxB0hMRwss8jZI7pHoyIr2QhDy9Y+BZa/ZmKVuQYJ7hHFhf/mbMuDm9wbl20KR/xaQK9iiGnkiqiCRhTMNexiWgn9QlHHtJZaPuYLyTHznFLuopO49TleVUY6y1OQ1+F3E6YyVdEP48KiMdlQxnnb4T4kt3m6g/2GB9Q3i6QkJwIDAQAB";

    static PublicKey key(String der) throws Exception {
        return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(der)));
    }

    @Test
    public void knowsBothLeakedKeys() throws Exception {
        assertTrue(LeakedKeys.contains(key(USER)));
        assertTrue(LeakedKeys.contains(key(DOMAIN)));
    }

    @Test
    public void anInstallsOwnKeyIsCreatedOnceAndKept() throws Exception {
        File f = new File(dir.getRoot(), "user.key");
        PublicKey first = AcmeFileUtils.loadOrCreate(f).getPublic();
        String saved = Files.readString(f.toPath());
        assertFalse(LeakedKeys.contains(first));
        assertEquals(first, AcmeFileUtils.loadOrCreate(f).getPublic());
        assertEquals(saved, Files.readString(f.toPath()));
    }
}
