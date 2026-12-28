package com.scaleguard.server.analytics;

import io.netty.handler.codec.http.DefaultHttpRequest;
import io.netty.handler.codec.http.HttpMethod;
import io.netty.handler.codec.http.HttpRequest;
import io.netty.handler.codec.http.HttpVersion;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.Function;

import static org.junit.Assert.*;

public class CrawlersTest {

    private static final String GOOGLEBOT = "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)", BINGBOT = "Mozilla/5.0 (compatible; bingbot/2.0)";
    private Function<String, String> reverse;
    private BiPredicate<String, String> forward;
    private final Map<String, String> names = Map.of("66.249.66.1", "crawl-66-249-66-1.googlebot.com", "203.0.113.5", "evil.example.com",
            "203.0.113.6", "crawl.googlebot.com.evil.example", "203.0.113.7", "fake.googlebot.com", "157.55.39.1", "msnbot-157-55-39-1.search.msn.com.");

    @Before
    public void fakeDns() {
        reverse = Crawlers.reverse;
        forward = Crawlers.forward;
        Crawlers.reverse = ip -> names.getOrDefault(ip, ip);
        Crawlers.forward = (host, ip) -> !host.startsWith("fake.") && host.equals(names.get(ip).replaceAll("\\.$", ""));
    }

    @After
    public void realDns() {
        Crawlers.reverse = reverse;
        Crawlers.forward = forward;
    }

    private static boolean settled(String ip, String ua) throws Exception {
        assertTrue("let through while it is looked up", Crawlers.verifiedSearchEngine(ip, ua));
        Thread.sleep(600);      // the lookup runs on its own thread
        return Crawlers.verifiedSearchEngine(ip, ua);
    }

    @Test
    public void searchEnginesAreProvedByTheirNetwork() throws Exception {
        assertEquals("Google", Crawlers.owner("66.249.66.1"));
        assertEquals("a trailing dot is the same name", "Microsoft", Crawlers.owner("157.55.39.1"));
        assertNull(Crawlers.owner("203.0.113.5"));
        assertNull("the engine's domain inside another name", Crawlers.owner("203.0.113.6"));
        assertNull("a name that doesn't lead back to the address", Crawlers.owner("203.0.113.7"));
        assertNull("no name at all", Crawlers.owner("198.51.100.1"));

        assertTrue(settled("66.249.66.1", GOOGLEBOT));
        assertFalse("Google's address, Bing's name", Crawlers.verifiedSearchEngine("66.249.66.1", BINGBOT));
        assertFalse("an impostor is refused once it is looked up", settled("203.0.113.5", GOOGLEBOT));
        assertFalse("browsers and AI crawlers are never search engines", Crawlers.verifiedSearchEngine("66.249.66.1", "Mozilla/5.0 Chrome/130"));
        assertFalse(Crawlers.verifiedSearchEngine("66.249.66.1", "GPTBot/1.2"));
        assertFalse(Crawlers.verifiedSearchEngine("66.249.66.1", null));
    }

    @Test
    public void aCrawlerIsNeverTurnedAwayWhileItIsLookedUp() throws Exception {
        CountDownLatch hold = new CountDownLatch(1);
        Crawlers.reverse = ip -> {
            try {
                hold.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return "crawl.googlebot.com";
        };
        Crawlers.forward = (h, ip) -> true;
        for (int i = 0; i < 50; i++) assertTrue("request " + i, Crawlers.verifiedSearchEngine("66.249.70.9", GOOGLEBOT));
        assertFalse("but an impostor gets no more than a few dozen through", Crawlers.verifiedSearchEngine("66.249.70.9", GOOGLEBOT));
        hold.countDown();
        Thread.sleep(600);
        assertTrue(Crawlers.verifiedSearchEngine("66.249.70.9", GOOGLEBOT));
    }

    private static HttpRequest get(String uri, String ua) {
        HttpRequest r = new DefaultHttpRequest(HttpVersion.HTTP_1_1, HttpMethod.GET, uri);
        r.headers().set("User-Agent", ua);
        return r;
    }

    @Test
    public void aRouteRefusesCrawlersByKindButNeverSearchEngines() {
        Crawlers.Policy p = new Crawlers.Policy();
        assertNull("nothing set: nothing looked at", Crawlers.refused(p, get("/", "GPTBot/1.2")));
        p.aiTraining = "block";
        p.seoTools = "block";
        p.aiSearch = "allow";
        assertEquals("GPTBot", Crawlers.refused(p, get("/pricing", "Mozilla/5.0; compatible; GPTBot/1.2")));
        assertEquals("AhrefsBot", Crawlers.refused(p, get("/", "AhrefsBot/7.0")));
        assertNull("it may still read robots.txt", Crawlers.refused(p, get("/robots.txt", "GPTBot/1.2")));
        assertNull(Crawlers.refused(p, get("/", "OAI-SearchBot/1.0")));
        assertNull(Crawlers.refused(p, get("/", "ChatGPT-User/1.0")));
        assertNull(Crawlers.refused(p, get("/", GOOGLEBOT)));
        assertNull(Crawlers.refused(p, get("/", "Mozilla/5.0 Chrome/130")));
        p.aiSearch = p.aiAssistants = "block";
        assertNull("there is no setting that refuses a search engine", Crawlers.refused(p, get("/", BINGBOT)));
        assertNull("or a link preview", Crawlers.refused(p, get("/", "facebookexternalhit/1.1")));
        assertNull(p.problem());
        p.seoTools = "maybe";
        assertNotNull(p.problem());
    }
}
