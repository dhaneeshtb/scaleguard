package com.scaleguard.server.security;

import org.junit.Assume;
import org.junit.Test;

import java.util.List;
import java.util.Map;

import static org.junit.Assert.*;

/** The database test needs -DargLine=-Duser.home=<tmpdir> so it never writes to the real configuration database. */
public class AdminAuditTest {

    @Test
    public void rangesAndLimits() {
        long now = 10L * 86_400_000L * 100;
        assertEquals(now - 86_400_000L, AdminAudit.since("24h", now));
        assertEquals(now - 30 * 86_400_000L, AdminAudit.since(null, now));
        assertEquals(0, AdminAudit.since("all", now));
        assertEquals("abc", AdminAudit.cut("abcdef", 3));
        assertNull(AdminAudit.cut(null, 3));
        assertEquals("a b", AdminAudit.cut("a\nb", 10));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void savesAndListsSignIns() throws Exception {
        String h = System.getProperty("user.home");
        Assume.assumeTrue("run with -DargLine=-Duser.home=<tmpdir>", h.contains("tmp") || h.contains("test"));
        long t = System.currentTimeMillis();
        AdminAudit.save(new AdminAudit.Entry(t - 2000, "admin", true, null, "203.0.113.5", "Mozilla/5.0 Firefox", "n1"));
        AdminAudit.save(new AdminAudit.Entry(t - 1000, "root", false, "Unknown user name", "198.51.100.9", "curl/8", "n1"));
        AdminAudit.save(new AdminAudit.Entry(t - 40L * 86_400_000L, "old", false, "Wrong password", "198.51.100.1", "curl/8", "n1"));

        Map<String, Object> all = AdminAudit.list(null, null, "24h", 200);
        List<Map<String, Object>> rows = (List<Map<String, Object>>) all.get("rows");
        assertTrue((long) all.get("success") >= 1 && (long) all.get("failure") >= 1);
        assertEquals("root", rows.get(0).get("user"));   // newest first
        assertEquals(false, rows.get(0).get("ok"));
        assertEquals("Unknown user name", rows.get(0).get("reason"));

        List<Map<String, Object>> fails = (List<Map<String, Object>>) AdminAudit.list("failure", "CURL", "24h", 200).get("rows");
        assertTrue(fails.stream().allMatch(r -> r.get("ok").equals(false)));
        assertTrue(fails.stream().noneMatch(r -> "old".equals(r.get("user"))));   // outside the range
        assertTrue(((List<?>) AdminAudit.list(null, "old", "90d", 200).get("rows")).size() >= 1);
    }
}
