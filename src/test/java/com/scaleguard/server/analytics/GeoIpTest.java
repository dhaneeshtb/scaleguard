package com.scaleguard.server.analytics;

import org.junit.Test;

import static org.junit.Assert.*;

public class GeoIpTest {

    @Test
    public void onlyPublicLiteralsAreLookedUp() {
        for (String ip : new String[]{"91.128.103.196", "8.8.8.8", "2a00:1450:4001:80b::200e"}) assertTrue(ip, GeoIp.isPublic(ip));
        for (String ip : new String[]{"127.0.0.1", "10.1.2.3", "192.168.1.9", "172.16.0.1", "100.64.0.1", "169.254.1.1", "0.0.0.0",
                "0:0:0:0:0:0:0:1", "::1", "fd00::1", "fe80::1", "2001:db8::1", "224.0.0.1", "203.0.113.5", "198.51.100.7", "example.com", "", "1.2.3.4:80"})
            assertFalse(ip, GeoIp.isPublic(ip));
    }

    private static GeoIp.Geo answer(String provider, int status, String body) throws GeoIp.Retry {
        return GeoIp.answer(GeoIpProviders.get(provider), "91.128.103.196", status, body);
    }

    @Test
    public void readsEveryServicesAnswer() throws Exception {
        GeoIp.Geo g = answer("ipgeolocation", 200, """
                {"ip":"91.128.103.196","location":{"country_code2":"SE","country_name":"Sweden","state_prov":"Stockholms län",
                 "city":"Stockholm","latitude":"59.32938","longitude":"18.06871"},"asn":{"organization":"Tele2 Sverige AB"}}""");
        assertEquals("SE", g.countryCode());
        assertEquals("Stockholm", g.city());
        assertEquals(59.32938, g.lat(), 1e-6);
        assertEquals("Tele2 Sverige AB", g.org());

        g = answer("ipinfo", 200, """
                {"ip":"91.128.103.196","city":"Stockholm","region":"Stockholm","country":"SE","loc":"59.3294,18.0687","org":"AS1257 Tele2"}""");
        assertEquals("Sweden", g.country());
        assertEquals(18.0687, g.lon(), 1e-6);

        g = answer("ipapico", 200, """
                {"ip":"91.128.103.196","city":"Stockholm","region":"Stockholm","country_code":"SE","country_name":"Sweden","latitude":59.33,"longitude":18.07,"org":"Tele2"}""");
        assertEquals(59.33, g.lat(), 1e-6);

        g = answer("ipapicom", 200, """
                {"status":"success","country":"Sweden","countryCode":"SE","regionName":"Stockholm","city":"Stockholm","lat":59.33,"lon":18.07,"isp":"Tele2"}""");
        assertEquals("Tele2", g.org());

        g = answer("ipstack", 200, """
                {"ip":"91.128.103.196","country_code":"SE","country_name":"Sweden","region_name":"Stockholm","city":"Stockholm","latitude":59.33,"longitude":18.07}""");
        assertEquals("Stockholm", g.region());

        g = answer("ip2location", 200, """
                {"ip":"91.128.103.196","country_code":"SE","country_name":"Sweden","region_name":"Stockholm","city_name":"Stockholm","latitude":59.33,"longitude":18.07,"as":"Tele2"}""");
        assertEquals("Stockholm", g.city());

        g = answer("maxmind-geolite", 200, """
                {"city":{"names":{"en":"Stockholm"}},"country":{"iso_code":"SE","names":{"en":"Sweden"}},"subdivisions":[{"names":{"en":"Stockholm County"}}],
                 "location":{"latitude":59.33,"longitude":18.07},"traits":{"autonomous_system_organization":"Tele2"}}""");
        assertEquals("Stockholm County", g.region());
        assertEquals("SE", g.countryCode());
    }

    @Test
    public void unplaceableIpsAreRememberedAndKeyOrLimitProblemsPause() throws Exception {
        assertNotNull(answer("ipgeolocation", 423, "{\"message\":\"'10.0.0.1' is a bogon IP address.\"}").error());
        assertEquals("reserved range", answer("ipapicom", 200, "{\"status\":\"fail\",\"message\":\"reserved range\"}").error());
        assertThrows(GeoIp.Retry.class, () -> answer("ipgeolocation", 401, "{\"message\":\"Provided API key is not valid.\"}"));
        assertThrows(GeoIp.Retry.class, () -> answer("ipinfo", 429, "{}"));
        assertThrows(GeoIp.Retry.class, () -> answer("ipstack", 200, "{\"success\":false,\"error\":{\"code\":101,\"info\":\"invalid access key\"}}"));
        assertThrows(GeoIp.Retry.class, () -> answer("ipapico", 200, "{\"error\":true,\"reason\":\"RateLimited\"}"));
    }
}
