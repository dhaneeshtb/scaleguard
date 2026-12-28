package com.scaleguard.server.dns;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import io.netty.handler.codec.dns.DefaultDnsQuestion;
import io.netty.handler.codec.dns.DefaultDnsRawRecord;
import io.netty.handler.codec.dns.DefaultDnsResponse;
import io.netty.handler.codec.dns.DnsQuestion;
import io.netty.handler.codec.dns.DnsRecord;
import io.netty.handler.codec.dns.DnsRecordType;
import io.netty.handler.codec.dns.DnsResponse;
import io.netty.handler.codec.dns.DnsResponseCode;
import io.netty.handler.codec.dns.DnsSection;
import io.netty.buffer.Unpooled;
import java.util.ArrayList;
import java.util.List;
import org.junit.Before;
import org.junit.Test;

/**
 * Tests for {@link DnsCache}: TTL expiry, TTL capping, LRU eviction, negative answer caching and the
 * answers that must never be cached (SERVFAIL, REFUSED and truncated responses).
 *
 * <p>Time is passed to the cache as {@code nowMs}, so these tests advance a virtual clock instead of sleeping.
 */
public class DnsCacheTest {

    private static final String NAME = "api.example.com";
    private static final int ONE_SECOND = 1000;

    private DnsCache cache;

    @Before
    public void setUp() {
        cache = new DnsCache();
    }

    @Test
    public void answersAreServedUntilTheShortestTtlRunsOut() {
        DnsResponse response = response(DnsResponseCode.NOERROR, 60, 10);
        cache.put(NAME, response, 0L);

        assertNotNull(cache.get(NAME, ONE_SECOND));
        assertNotNull(cache.get(NAME, 10 * ONE_SECOND - 1));
        assertNull(cache.get(NAME, 10 * ONE_SECOND));
        assertNull(cache.get(NAME, 60 * ONE_SECOND));
    }

    @Test
    public void ttlIsCappedAtOneDay() {
        cache.put(NAME, response(DnsResponseCode.NOERROR, 999999), 0L);
        assertEquals(DnsCache.MAX_TTL, cache.ttlFor(NAME, ONE_SECOND));

        assertNotNull(cache.get(NAME, DnsCache.MAX_TTL * ONE_SECOND - 1));
        assertNull(cache.get(NAME, DnsCache.MAX_TTL * ONE_SECOND));
    }

    @Test
    public void answersWithZeroTtlAreNotCached() {
        cache.put(NAME, response(DnsResponseCode.NOERROR, 0), 0L);
        assertNull(cache.get(NAME, ONE_SECOND));
        assertEquals(0, cache.size());
    }

    @Test
    public void cacheKeyIgnoresCaseAndTheTrailingDot() {
        cache.put(NAME, response(DnsResponseCode.NOERROR, 30), 0L);

        assertEquals(30, cache.ttlFor("API.EXAMPLE.COM", ONE_SECOND));
        assertEquals(30, cache.ttlFor("api.example.com.", ONE_SECOND));
        assertEquals(30, cache.ttlFor("Api.Example.Com.", 2 * ONE_SECOND));
        assertNotNull(cache.get("API.EXAMPLE.COM.", 5 * ONE_SECOND));
    }

    @Test
    public void leastRecentlyUsedEntryIsEvictedWhenTheCacheIsFull() {
        DnsCache small = new DnsCache(2);
        small.put("a.example.com", response(DnsResponseCode.NOERROR, 60), 0L);
        small.put("b.example.com", response(DnsResponseCode.NOERROR, 60), 0L);

        assertNotNull(small.get("a.example.com", ONE_SECOND));
        small.put("c.example.com", response(DnsResponseCode.NOERROR, 60), 2 * ONE_SECOND);

        assertNotNull(small.get("a.example.com", 2 * ONE_SECOND));
        assertNull("b was read least recently, so it made room for c", small.get("b.example.com", 2 * ONE_SECOND));
        assertNotNull(small.get("c.example.com", 2 * ONE_SECOND));
        assertEquals(2, small.size());
    }

    @Test
    public void cacheOfZeroSizeStoresNothing() {
        DnsCache none = new DnsCache(0);
        none.put(NAME, response(DnsResponseCode.NOERROR, 60), 0L);
        assertNull(none.get(NAME, ONE_SECOND));
        assertEquals(0, none.size());
    }

    @Test
    public void negativeAnswerTtlUsesTheSoaMinimum() {
        cache.put(NAME, nxdomain(3600, 300), 0L);
        assertEquals(300, cache.ttlFor(NAME, ONE_SECOND));

        cache.put(NAME, nxdomain(60, 3600), 10 * ONE_SECOND);
        assertEquals(60, cache.ttlFor(NAME, 11 * ONE_SECOND));
    }

    @Test
    public void negativeAnswerTtlIsCappedAtOneHour() {
        cache.put(NAME, nxdomain(86400, 86400), 0L);
        assertEquals(DnsCache.MAX_NEG_TTL, cache.ttlFor(NAME, ONE_SECOND));

        assertNotNull(cache.get(NAME, DnsCache.MAX_NEG_TTL * ONE_SECOND - 1));
        assertNull(cache.get(NAME, DnsCache.MAX_NEG_TTL * ONE_SECOND));
    }

    @Test
    public void negativeAnswerWithoutSoaFallsBackToTheDefaultTtl() {
        cache.put(NAME, nxdomain(0, 0), 0L);
        assertEquals(DnsCache.DEFAULT_NEG_TTL, cache.ttlFor(NAME, ONE_SECOND));

        assertNotNull(cache.get(NAME, DnsCache.DEFAULT_NEG_TTL * ONE_SECOND - 1));
        assertNull(cache.get(NAME, DnsCache.DEFAULT_NEG_TTL * ONE_SECOND));
    }

    @Test
    public void noDataAnswersAreCachedAsNegativeAnswers() {
        DefaultDnsResponse response = new DefaultDnsResponse(1);
        response.addSection(DnsSection.QUESTION, new DefaultDnsQuestion(NAME, DnsRecordType.A));
        response.addSection(DnsSection.AUTHORITY, soa(3600, 120));
        cache.put(NAME, response, 0L);

        assertEquals(120, cache.ttlFor(NAME, ONE_SECOND));
        assertNotNull(cache.get(NAME, ONE_SECOND));
    }

    @Test
    public void serverFailIsNotCached() {
        DefaultDnsResponse response = new DefaultDnsResponse(1);
        response.addSection(DnsSection.QUESTION, new DefaultDnsQuestion(NAME, DnsRecordType.A));
        cache.put(NAME, response, DnsResponseCode.SERVFAIL, List.of(), 0L);

        assertNull(cache.get(NAME, ONE_SECOND));
        assertEquals(0, cache.size());
    }

    @Test
    public void refusedIsNotCached() {
        cache.put(NAME, response(DnsResponseCode.REFUSED, 60), 0L);
        assertNull(cache.get(NAME, ONE_SECOND));
        assertEquals(0, cache.size());
    }

    @Test
    public void truncatedAnswersAreNotCached() {
        DefaultDnsResponse response = new DefaultDnsResponse(1, true);
        response.addSection(DnsSection.QUESTION, new DefaultDnsQuestion(NAME, DnsRecordType.A));
        response.addSection(DnsSection.ANSWER, answer(60));
        cache.put(NAME, response, 0L);

        assertNull(cache.get(NAME, ONE_SECOND));
        assertEquals(0, cache.size());
    }

    @Test
    public void clearDropsEverything() {
        cache.put(NAME, response(DnsResponseCode.NOERROR, 60), 0L);
        assertEquals(1, cache.size());

        cache.clear();
        assertEquals(0, cache.size());
        assertNull(cache.get(NAME, ONE_SECOND));
    }

    private DnsResponse response(DnsResponseCode code, long ttl) {
        return response(code, ttl, ttl);
    }

    private DnsResponse response(DnsResponseCode code, long answerTtl, long authorityTtl) {
        DefaultDnsResponse response = new DefaultDnsResponse(1);
        response.addSection(DnsSection.QUESTION, new DefaultDnsQuestion(NAME, DnsRecordType.A));
        if (code == DnsResponseCode.NOERROR) {
            response.addSection(DnsSection.ANSWER, answer(answerTtl));
            response.addSection(DnsSection.AUTHORITY, soa(authorityTtl, authorityTtl));
        }
        return response;
    }

    private DnsResponse nxdomain(long soaTtl, long soaMinimum) {
        DefaultDnsResponse response = new DefaultDnsResponse(1);
        response.addSection(DnsSection.QUESTION, new DefaultDnsQuestion(NAME, DnsRecordType.A));
        response.addSection(DnsSection.AUTHORITY, soa(soaTtl, soaMinimum));
        return response;
    }

    private DnsRecord answer(long ttl) {
        return new DefaultDnsRawRecord(NAME, DnsRecordType.A, ttl, Unpooled.wrappedBuffer(new byte[] {127, 0, 0, 1}));
    }

    private DnsRecord soa(long ttl, long minimum) {
        String rdata = "\\x00\\x05example\\x03com\\x00\\x07ns1" + String.format("%08x", minimum);
        return new DefaultDnsRawRecord(NAME, DnsRecordType.SOA, ttl, Unpooled.wrappedBuffer(rdata.getBytes()));
    }
}
