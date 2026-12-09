package com.scaleguard.server.certificates;

import com.scaleguard.server.http.router.SourceSystem;
import org.junit.Test;

import java.util.Map;

import static org.junit.Assert.*;

/** Quick Mapping's certificate runs in the background and says plainly why it stopped. */
public class CertificateJobsTest {

    @Test
    public void aHostThatDoesNotResolveFailsWithTheDnsFix() throws Exception {
        SourceSystem ss = new SourceSystem();
        ss.setHost("sg-cert-job.invalid");
        assertEquals("none", CertificateJobs.progress("sg-cert-job.invalid").get("state"));

        CertificateJobs.run(ss, "sg-cert-job.invalid");
        Map<String, Object> p = CertificateJobs.progress("SG-cert-job.invalid");
        assertEquals("failed", p.get("state"));
        assertTrue((String) p.get("message"), ((String) p.get("message")).startsWith("sg-cert-job.invalid doesn't resolve yet: add a DNS A record"));
        assertNull("nothing ordered", ss.getCertificateId());
    }

    @Test
    public void reasonsAreTheUnderlyingMessage() {
        Exception io = new java.io.IOException("connect timed out");
        assertEquals("connect timed out", CertificateJobs.reason(new RuntimeException(io)));
        assertEquals("HTTP challenge endpoint unreachable", CertificateJobs.reason(new RuntimeException("HTTP challenge endpoint unreachable", io)));
    }
}
