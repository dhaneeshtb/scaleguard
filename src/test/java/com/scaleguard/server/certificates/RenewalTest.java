package com.scaleguard.server.certificates;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class RenewalTest {
    private static JsonNode row(String order) throws Exception {
        ObjectMapper m = new ObjectMapper();
        return m.createObjectNode().put("json", order);
    }

    @Test
    public void aRejectedOrForgottenRenewalIsTriedAgain() throws Exception {
        assertTrue(CertificateRenewalWatcher.gaveUp(row("{\"status\":\"invalid\"}")));
        assertTrue(CertificateRenewalWatcher.gaveUp(row("{\"status\":\"pending\",\"expires\":\"2020-01-01T00:00:00Z\"}")));
        assertFalse(CertificateRenewalWatcher.gaveUp(row("{\"status\":\"pending\",\"expires\":\"2999-01-01T00:00:00Z\"}")));
        assertFalse(CertificateRenewalWatcher.gaveUp(row("{\"status\":\"valid\",\"expires\":\"2020-01-01T00:00:00Z\"}")));
        assertFalse(CertificateRenewalWatcher.gaveUp(row("{}")));
    }
}
