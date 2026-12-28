package com.scaleguard.server.security.oauth;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

/** Client secrets and refresh tokens: only hashes are stored, so a mistake here locks clients out or lets anyone in. */
public class SecretsTest {

    @Test
    public void secretMatchesItsOwnHashOnly() {
        String secret = Secrets.newSecret();
        String stored = Secrets.hash(secret);
        assertTrue(Secrets.matches(secret, stored));
        assertFalse(Secrets.matches(Secrets.newSecret(), stored));
        assertFalse("one character more", Secrets.matches(secret + "x", stored));
        assertFalse("other case", Secrets.matches(secret.toUpperCase(), stored));
        assertFalse(Secrets.matches("", stored));
    }

    @Test
    public void secretWithOtherCharactersMatches() {
        String secret = "imported $ecret: p\u00e4ss";
        assertTrue(Secrets.matches(secret, Secrets.hash(secret)));
    }

    @Test
    public void nullIsRefused() {
        assertFalse(Secrets.matches(null, Secrets.hash("secret-1")));
        assertFalse(Secrets.matches("secret-1", null));
        assertFalse(Secrets.matches(null, null));
    }

    @Test
    public void unhashedOrBrokenStoredValuesAreRefused() {
        assertFalse("plain text", Secrets.matches("secret-1", "secret-1"));
        assertFalse("empty", Secrets.matches("", ""));
        assertFalse("no hash", Secrets.matches("secret-1", "sha256$salt"));
        assertFalse("empty hash", Secrets.matches("secret-1", "sha256$salt$"));
        assertFalse("the stored value is not a password", Secrets.matches(Secrets.hash("secret-1"), Secrets.hash("secret-1")));
    }

    @Test
    public void everyHashHasItsOwnSalt() {
        String first = Secrets.hash("secret-1");
        String second = Secrets.hash("secret-1");
        assertNotEquals(first, second);
        assertTrue(Secrets.matches("secret-1", first));
        assertTrue(Secrets.matches("secret-1", second));
    }

    @Test
    public void hashDoesNotContainTheSecret() {
        String stored = Secrets.hash("secret-1");
        assertFalse(stored.contains("secret-1"));
        assertTrue(Secrets.isHashed(stored));
        assertFalse(Secrets.isHashed("secret-1"));
        assertFalse(Secrets.isHashed(null));
    }

    @Test
    public void hintShowsOnlyTheLastFourCharacters() {
        assertEquals("\u2026wxyz", Secrets.hint("sgs_abcdefwxyz"));
        assertEquals("too short to show anything", "", Secrets.hint("1234567"));
        assertEquals("", Secrets.hint(null));
    }

    @Test
    public void newValuesAreRandomAndCarryTheirPrefix() {
        assertTrue(Secrets.newSecret().matches("sgs_[A-Za-z0-9_-]{43}"));
        assertTrue(Secrets.newRefreshToken().matches("sgr_[A-Za-z0-9_-]{43}"));
        assertTrue(Secrets.newClientId().matches("sgc_[A-Za-z0-9_-]{20}"));
        assertNotEquals(Secrets.newSecret(), Secrets.newSecret());
    }

    @Test
    public void lookupKeyIsTheSameEachTime() {
        String token = Secrets.newRefreshToken();
        assertEquals(Secrets.lookupKey(token), Secrets.lookupKey(token));
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Secrets.lookupKey("abc"));
    }
}
