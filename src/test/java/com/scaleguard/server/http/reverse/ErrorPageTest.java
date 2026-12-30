package com.scaleguard.server.http.reverse;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ErrorPageTest {
    @Test
    public void onlyAPersonOpeningAPageGetsThePage() {
        assertTrue("a browser opening an address", ErrorPage.wanted("text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8"));
        assertFalse("fetch() and curl", ErrorPage.wanted("*/*"));
        assertFalse("the admin console and most API clients", ErrorPage.wanted("application/json, text/plain, */*"));
        assertFalse(ErrorPage.wanted(null));
    }

    @Test
    public void thePageSaysWhatHappenedWithoutSayingHowTheSiteIsBuilt() {
        String html = ErrorPage.html(502, "inc_<b>1");
        assertTrue(html.contains("This site can't be reached right now") && html.contains("ScaleGuard") && html.contains("Try again"));
        assertTrue("what is quoted back is escaped", html.contains("inc_&lt;b&gt;1") && !html.contains("inc_<b>1"));
        assertFalse("nothing is loaded from elsewhere, nothing runs", html.contains("<script") || html.contains("http://") || html.contains("https://"));
        assertFalse("a refusal is not something to retry", ErrorPage.html(403, "").contains("Try again"));
    }
}
