package org.shredzone.acme4j;

import java.security.MessageDigest;
import java.security.PublicKey;
import java.util.HexFormat;
import java.util.Set;

/**
 * The user.key and domain.key that were committed to the public repository between February 2024 and March 2025. Anyone can download
 * their private halves, so an install that picked them up from an old clone must not go on using them.
 */
public final class LeakedKeys {

    /** SHA-256 of the public keys (SubjectPublicKeyInfo). */
    private static final Set<String> FINGERPRINTS = Set.of(
            "d323f12f5fe97887d718632d16abca4c31a7c19e0644a9b797abc7eaa13458d3",    // user.key
            "e05bdf7cbd6a31dcaf3b7850be49f903b1c5601fae26bad633cbbe1541d04b51");   // domain.key

    private LeakedKeys() {}

    public static boolean contains(PublicKey key) {
        try {
            return FINGERPRINTS.contains(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getEncoded())));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);   // every JDK has SHA-256
        }
    }
}
