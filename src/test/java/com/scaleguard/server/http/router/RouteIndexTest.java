package com.scaleguard.server.http.router;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

/** Looking a route up through the index by host must give exactly the route that going through the whole list gives. */
public class RouteIndexTest {
    private static SourceSystem route(String id, String host, String port, String path) {
        SourceSystem s = new SourceSystem();
        s.setId(id);
        s.setHost(host);
        s.setPort(port);
        s.setBasePath(path);
        return s;
    }

    @Test
    public void theIndexFindsTheSameRouteAsTheWholeList() {
        List<SourceSystem> all = new ArrayList<>();
        for (int i = 0; i < 200; i++) all.add(route("r" + i, "site" + i + ".example.com", "443", "/"));
        all.add(route("api", "shop.example.com", "443", "/api"));
        all.add(route("root", "shop.example.com", "443", "/"));
        all.add(route("other-port", "shop.example.com", "8443", "/"));
        all.add(route("own-port", "Dev.Example.com:9000", "443", "/"));
        all.add(route("late-api", "site7.example.com", "443", "/api"));
        Map<String, List<SourceSystem>> index = RouteTable.byHost(all);
        String[][] asked = {
                {"shop.example.com", "443", "/api/orders"}, {"shop.example.com", "443", "/index.html"}, {"SHOP.Example.COM", "443", "/api"},
                {"shop.example.com:8443", "443", "/x"}, {"shop.example.com", "8443", "/x"}, {"dev.example.com:9000", "443", "/"},
                {"dev.example.com", "443", "/"}, {"site7.example.com", "443", "/api/x"}, {"site199.example.com", "443", "/"},
                {"nobody.example.com", "443", "/"}, {"shop.example.com", "80", "/"}, {"shop.example.com.evil.test", "443", "/"}};
        for (String[] a : asked) {
            SourceSystem whole = RouteTable.match(all, a[0], a[1], a[2], null);
            List<SourceSystem> ofHost = index.getOrDefault(RouteTable.hostKey(a[0]), List.of());
            assertSame(a[0] + " " + a[1] + " " + a[2], whole, RouteTable.match(ofHost, a[0], a[1], a[2], null));
        }
        assertEquals("api", RouteTable.match(all, "shop.example.com", "443", "/api/orders", null).getId());
        assertEquals("the first route in the list that fits wins, as before", "r7", RouteTable.match(all, "site7.example.com", "443", "/api/x", null).getId());
        assertEquals("no new text for a plain lower-case host", "shop.example.com", RouteTable.hostKey("shop.example.com"));
        assertSame("shop.example.com", RouteTable.hostKey("shop.example.com"));
        assertEquals("dev.example.com", RouteTable.hostKey("Dev.Example.com:9000"));
    }
}
