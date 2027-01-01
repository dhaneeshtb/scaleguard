package com.scaleguard.server.agents;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.util.Arrays;
import java.util.Base64;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Changing an agent's key: which key a message counts for, and what shows that an agent holds the key it offers. */
public class AgentKeysTest {

    private static String raw(KeyPair k) {      // the 32 bytes agents send: the end of the encoded public key
        byte[] e = k.getPublic().getEncoded();
        return Base64.getEncoder().encodeToString(Arrays.copyOfRange(e, e.length - 32, e.length));
    }

    private static String sign(KeyPair k, String message) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(k.getPrivate());
        s.update(message.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(s.sign());
    }

    @Test
    public void bothKeysCountDuringAChangeAndOnlyTheNewOneAfter() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("Ed25519");
        KeyPair old = g.generateKeyPair(), fresh = g.generateKeyPair(), stranger = g.generateKeyPair();
        String msg = "{\"agentId\":\"ag_1\"}";
        assertEquals("current", AgentStore.signedBy(msg, sign(old, msg), raw(old), ""));
        assertNull("no change under way: only the one key", AgentStore.signedBy(msg, sign(fresh, msg), raw(old), ""));
        assertEquals("during the change the old key still works", "current", AgentStore.signedBy(msg, sign(old, msg), raw(old), raw(fresh)));
        assertEquals("next", AgentStore.signedBy(msg, sign(fresh, msg), raw(old), raw(fresh)));
        assertNull(AgentStore.signedBy(msg, sign(stranger, msg), raw(old), raw(fresh)));
        assertNull("after the change the old key is refused", AgentStore.signedBy(msg, sign(old, msg), raw(fresh), ""));
        assertNull("a signature for another message", AgentStore.signedBy(msg + " ", sign(old, msg), raw(old), ""));
        assertNull("rubbish is refused, not an error", AgentStore.signedBy(msg, "not base64!", raw(old), "also not a key"));
    }

    @Test
    public void aNewKeyIsTakenOnlyFromWhoeverHoldsIt() throws Exception {
        KeyPairGenerator g = KeyPairGenerator.getInstance("Ed25519");
        KeyPair fresh = g.generateKeyPair(), other = g.generateKeyPair();
        assertTrue(AgentStore.holds("ag_1", raw(fresh), sign(fresh, "ag_1\n" + raw(fresh))));
        assertFalse("someone else's public key, offered without its private half", AgentStore.holds("ag_1", raw(other), sign(fresh, "ag_1\n" + raw(other))));
        assertFalse("a proof made for another agent", AgentStore.holds("ag_2", raw(fresh), sign(fresh, "ag_1\n" + raw(fresh))));
    }
}
