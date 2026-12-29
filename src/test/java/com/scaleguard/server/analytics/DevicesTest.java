package com.scaleguard.server.analytics;

import org.junit.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.Map;

import static org.junit.Assert.assertEquals;

public class DevicesTest {

    @Test
    public void tellsDevicesPlatformsAndBrowsersApart() throws Exception {
        String[][] seen = {
                {"1.0.0.1", "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1"},
                {"1.0.0.1", "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.1 Mobile/15E148 Safari/604.1"},
                {"1.0.0.2", "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Mobile Safari/537.36"},
                {"1.0.0.3", "Mozilla/5.0 (Linux; Android 14; SM-X710) AppleWebKit/537.36 (KHTML, like Gecko) SamsungBrowser/26.0 Chrome/122.0.0.0 Safari/537.36"},
                {"1.0.0.4", "Mozilla/5.0 (iPad; CPU OS 17_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) CriOS/130.0 Mobile/15E148 Safari/604.1"},
                {"1.0.0.5", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0"},
                {"1.0.0.6", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15"},
                {"1.0.0.7", "Mozilla/5.0 (X11; Linux x86_64; rv:132.0) Gecko/20100101 Firefox/132.0"},
                {"1.0.0.8", "okhttp/4.12.0"},
                {"1.0.0.9", "MyShop/3.2 CFNetwork/1568.200.51 Darwin/24.1.0"},
                {"1.0.0.10", "Mozilla/5.0 (compatible; Googlebot/2.1; +http://www.google.com/bot.html)"},
                {"1.0.0.11", "curl/8.7.1"},
                {"1.0.0.12", null},
                {"1.0.0.13", "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148 [FBAN/FBIOS;FBAV/480.0]"},
                {"1.0.0.14", "Mozilla/5.0 (Linux; Android 13; Pixel Watch) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"},
                {"1.0.0.15", "Mozilla/5.0 (PlayStation; PlayStation 5/8.20) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.4 Safari/605.1.15"},
                {"1.0.0.16", "Mozilla/5.0 (Windows NT 10.0; Win64; x64; Xbox; Xbox One) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Edg/130.0.0.0"},
                {"1.0.0.17", "Mozilla/5.0 (Nintendo Switch; WifiWebAuthApplet) AppleWebKit/601.6 (KHTML, like Gecko) NF/6.0.1.15.4 NintendoBrowser/5.1.0.20393"},
                {"1.0.0.18", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Vivaldi/7.0.3495.29"},
                {"1.0.0.19", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36 Brave/130.0.0.0"},
                {"1.0.0.20", "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36 Ddg/5.200.0"},
                {"1.0.0.21", "Mozilla/5.0 (Linux; HarmonyOS 4.2; ALN-AL00) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/114.0.0.0 Mobile Safari/537.36 HuaweiBrowser/15.0.1.320"},
                {"1.0.0.22", "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 Mobile/15E148 WhatsApp/24.1.0"},
        };
        Map<String, Long> visitors = new HashMap<>();
        try (Connection db = DriverManager.getConnection("jdbc:duckdb:")) {
            db.createStatement().execute("CREATE TABLE access_log_raw (ts_ms BIGINT, client_ip VARCHAR, user_agent VARCHAR)");
            try (PreparedStatement ps = db.prepareStatement("INSERT INTO access_log_raw VALUES (1, ?, ?)")) {
                for (String[] s : seen) {
                    ps.setString(1, s[0]);
                    ps.setString(2, s[1]);
                    ps.executeUpdate();
                }
            }
            try (ResultSet rs = db.createStatement().executeQuery(Devices.sql(" WHERE ts_ms >= 0"))) {
                while (rs.next()) visitors.put(rs.getString("dim") + ":" + rs.getString("name"), rs.getLong("visitors"));
            }
        }
        assertEquals("two iPhones, one Android phone, two apps; the iPhone's second request is the same visitor", 8L, (long) visitors.get("device:Mobile"));
        assertEquals("an Android tablet and an iPad", 2L, (long) visitors.get("device:Tablet"));
        assertEquals(5L, (long) visitors.get("device:Desktop"));
        assertEquals(1L, (long) visitors.get("device:Smart watch"));
        assertEquals("PlayStation, Xbox and Nintendo Switch", 3L, (long) visitors.get("device:Game console"));
        assertEquals(1L, (long) visitors.get("device:Crawlers and monitors"));
        assertEquals("curl, and a request that names nothing", 2L, (long) visitors.get("device:Scripts and API clients"));
        assertEquals(3L, (long) visitors.get("platform:iPhone"));
        assertEquals(1L, (long) visitors.get("platform:iPad"));
        assertEquals("phone, tablet, the okhttp app, the watch and the DuckDuckGo browser", 5L, (long) visitors.get("platform:Android"));
        assertEquals(1L, (long) visitors.get("platform:HarmonyOS"));
        assertEquals(1L, (long) visitors.get("platform:PlayStation"));
        assertEquals(1L, (long) visitors.get("platform:Xbox"));
        assertEquals(1L, (long) visitors.get("platform:Nintendo"));
        assertEquals(1L, (long) visitors.get("platform:Apple app"));
        assertEquals(3L, (long) visitors.get("platform:Windows"));
        assertEquals(1L, (long) visitors.get("platform:macOS"));
        assertEquals(1L, (long) visitors.get("platform:Linux"));
        assertEquals("crawlers and scripts have no platform", 19L, visitors.entrySet().stream().filter(e -> e.getKey().startsWith("platform:")).mapToLong(Map.Entry::getValue).sum());
        assertEquals(2L, (long) visitors.get("browser:In an app"));
        assertEquals(2L, (long) visitors.get("browser:Inside a social app"));
        assertEquals(2L, (long) visitors.get("browser:Edge"));
        assertEquals(1L, (long) visitors.get("browser:Samsung Internet"));
        assertEquals(1L, (long) visitors.get("browser:Firefox"));
        assertEquals(1L, (long) visitors.get("browser:Vivaldi"));
        assertEquals(1L, (long) visitors.get("browser:Brave"));
        assertEquals(1L, (long) visitors.get("browser:DuckDuckGo"));
        assertEquals(1L, (long) visitors.get("browser:Huawei Browser"));
        assertEquals(1L, (long) visitors.get("browser:Nintendo Browser"));
        assertEquals("Android Chrome, Chrome on the iPad and the watch", 3L, (long) visitors.get("browser:Chrome"));
        assertEquals("the iPhone, the Mac and the PlayStation", 3L, (long) visitors.get("browser:Safari"));
    }
}
