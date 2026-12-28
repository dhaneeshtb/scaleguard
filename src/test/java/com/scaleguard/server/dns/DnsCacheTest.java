package com.scaleguard.server.dns;

import com.scaleguard.server.dns.DnsWire.Message;
import com.scaleguard.server.dns.DnsWire.Rr;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

/**
 * How long upstream answers are kept, which one makes room when the cache is full, and what is never cached.
 *
 * <p>The cache is told the time, so these tests never sleep.
 */
public class DnsCacheTest {

    private static final String KEY = key("api.example.com");
    private static final long SECOND = 1000;

    private final DnsCache cache = new DnsCache(100);

    // ── answers ──

    @Test
    public void answerIsServedUntilItsShortestTtlRunsOut() {
        cache.put(KEY, answers(60, 10), 0);
        assertEquals(2, cache.get(KEY, 10 * SECOND - 1).answers().size());
        assertNull(cache.get(KEY, 10 * SECOND));
        assertEquals("an expired entry is removed", 0, cache.size());
    }

    @Test
    public void ageCountsFromWhenTheAnswerWasStored() {
        cache.put(KEY, answers(60), 5 * SECOND);
        assertEquals(7, cache.get(KEY, 12 * SECOND).ageSeconds(12 * SECOND));
    }

    @Test
    public void ttlIsCappedAtOneDay() {
        assertEquals(DnsCache.MAX_TTL, DnsCache.ttlFor(answers(999_999)));
    }

    @Test
    public void zeroTtlIsNotCached() {
        assertNotCached(answers(0));
        assertNotCached(answers(60, 0));
    }

    @Test
    public void keyIgnoresCaseAndTheTrailingDotButNotTheType() {
        cache.put(KEY, answers(30), 0);
        assertNotNull(cache.get(key("API.Example.COM."), 0));
        assertNull(cache.get(DnsCache.key("api.example.com", DnsWire.TYPE_MX, DnsWire.CLASS_IN), 0));
    }

    // ── size ──

    @Test
    public void leastRecentlyUsedEntryMakesRoom() {
        DnsCache small = new DnsCache(2);
        small.put(key("a.example.com"), answers(60), 0);
        small.put(key("b.example.com"), answers(60), 0);
        small.get(key("a.example.com"), SECOND);
        small.put(key("c.example.com"), answers(60), SECOND);

        assertEquals(2, small.size());
        assertNotNull(small.get(key("a.example.com"), SECOND));
        assertNull("b was used least recently", small.get(key("b.example.com"), SECOND));
        assertNotNull(small.get(key("c.example.com"), SECOND));
    }

    @Test
    public void cacheOfSizeZeroStoresNothing() {
        DnsCache none = new DnsCache(0);
        none.put(KEY, answers(60), 0);
        assertEquals(0, none.size());
    }

    @Test
    public void clearDropsEverything() {
        cache.put(KEY, answers(60), 0);
        cache.clear();
        assertNull(cache.get(KEY, 0));
    }

    // ── negative answers (RFC 2308) ──

    @Test
    public void negativeTtlIsTheSmallerOfTheSoaTtlAndItsMinimum() {
        for (int rcode : new int[]{DnsWire.RCODE_NXDOMAIN, DnsWire.RCODE_NOERROR}) {   // no such name, and a name without this type
            assertEquals(300, DnsCache.ttlFor(negative(rcode, 3600, 300)));
            assertEquals(60, DnsCache.ttlFor(negative(rcode, 60, 3600)));
        }
    }

    @Test
    public void negativeAnswerIsServedUntilItExpires() {
        cache.put(KEY, negative(DnsWire.RCODE_NXDOMAIN, 3600, 300), 0);
        assertEquals(DnsWire.RCODE_NXDOMAIN, cache.get(KEY, 300 * SECOND - 1).rcode());
        assertNull(cache.get(KEY, 300 * SECOND));
    }

    @Test
    public void negativeTtlIsCappedAtOneHour() {
        assertEquals(DnsCache.MAX_NEG_TTL, DnsCache.ttlFor(negative(DnsWire.RCODE_NXDOMAIN, 86_400, 86_400)));
    }

    @Test
    public void negativeAnswerWithoutSoaGetsTheDefaultTtl() {
        assertEquals(DnsCache.DEFAULT_NEG_TTL, DnsCache.ttlFor(message(DnsWire.RCODE_NXDOMAIN)));
    }

    // ── never cached ──

    @Test
    public void failuresAreNotCached() {
        for (int rcode : new int[]{DnsWire.RCODE_SERVFAIL, DnsWire.RCODE_REFUSED}) {
            Message m = answers(60);
            m.flags |= rcode;
            assertNotCached(m);
        }
    }

    @Test
    public void truncatedAnswerIsNotCached() {
        Message m = answers(60);
        m.flags |= 0x0200;
        assertNotCached(m);
    }

    private void assertNotCached(Message m) {
        cache.put(KEY, m, 0);
        assertEquals(0, cache.size());
    }

    private static String key(String name) {
        return DnsCache.key(name, DnsWire.TYPE_A, DnsWire.CLASS_IN);
    }

    private static Message message(int rcode) {
        Message m = new Message();
        m.flags = rcode;
        return m;
    }

    private static Message answers(long... ttls) {
        Message m = message(DnsWire.RCODE_NOERROR);
        for (long ttl : ttls) m.answers.add(new Rr("api.example.com", DnsWire.TYPE_A, DnsWire.CLASS_IN, ttl, new byte[]{127, 0, 0, 1}));
        return m;
    }

    private static Message negative(int rcode, long soaTtl, int soaMinimum) {
        Message m = message(rcode);
        m.authority.add(new Rr("example.com", DnsWire.TYPE_SOA, DnsWire.CLASS_IN, soaTtl,
                DnsWire.soaRdata("ns1.example.com", "admin.example.com", 1, 3600, 600, 86_400, soaMinimum)));
        return m;
    }
}
