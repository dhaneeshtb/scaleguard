package com.scaleguard.server.analytics;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.zip.GZIPOutputStream;

import static org.junit.Assert.*;

public class TrafficReplayerTest {

    private static byte[] b(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String cmp(String exp, String act, Set<String> ignore) {
        return TrafficReplayer.compare(200, "[]", b(exp), false, 200, null, b(act), ignore);
    }

    @Test
    public void statusMismatch() {
        assertEquals("status 200 → 500", TrafficReplayer.compare(200, "[]", b("x"), false, 500, null, b("x"), Set.of()));
    }

    @Test
    public void jsonEqualIgnoringOrderAndFields() {
        assertNull(cmp("{\"a\":1,\"b\":2}", "{\"b\":2,\"a\":1}", Set.of()));
        assertNull(cmp("{\"id\":\"x1\",\"items\":[{\"ts\":1,\"v\":3}]}", "{\"id\":\"y9\",\"items\":[{\"ts\":2,\"v\":3}]}", Set.of("id", "ts")));
    }

    @Test
    public void reportsFirstDifferingPath() {
        assertEquals("JSON differs at $.items[0].v", cmp("{\"items\":[{\"v\":3}]}", "{\"items\":[{\"v\":4}]}", Set.of()));
        assertEquals("JSON differs at $.gone (missing)", cmp("{\"gone\":1}", "{}", Set.of()));
        assertEquals("JSON differs at $.list (length 1 → 2)", cmp("{\"list\":[1]}", "{\"list\":[1,2]}", Set.of()));
    }

    @Test
    public void nonJsonBodies() {
        assertNull(cmp("hello", "hello", Set.of()));
        assertEquals("body differs (5 → 5 bytes)", cmp("hello", "world", Set.of()));
    }

    @Test
    public void gzipComparedDecompressed() throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        try (GZIPOutputStream g = new GZIPOutputStream(bo)) { g.write(b("{\"a\":1}")); }
        assertNull(TrafficReplayer.compare(200, "[[\"Content-Encoding\",\"gzip\"]]", bo.toByteArray(), false, 200, null, b("{\"a\":1}"), Set.of()));
    }

    @Test
    public void truncatedRecordingComparesStatusOnly() {
        assertNull(TrafficReplayer.compare(200, "[]", b("part"), true, 200, null, b("whole body"), Set.of()));
    }

    @Test
    public void captureFilters() {
        java.util.List<Object> args = new java.util.ArrayList<>();
        assertEquals(" AND uri ILIKE ? ESCAPE '\\' AND method = ? AND status BETWEEN ? AND ?",
                TrafficRoute.filters(java.util.Map.of("q", "50%_off", "method", "post", "status", "5xx"), args));
        assertEquals(java.util.List.of("%50\\%\\_off%", "POST", 500, 599), args);
        args.clear();
        assertEquals(" AND status = ?", TrafficRoute.filters(java.util.Map.of("status", "404", "q", " "), args));
        assertEquals(java.util.List.of(404), args);
        assertThrows(IllegalArgumentException.class, () -> TrafficRoute.filters(java.util.Map.of("status", "bad"), new java.util.ArrayList<>()));
    }

    @Test
    public void captureClientFilterFindsIpsAndPlaces() throws Exception {
        try (java.sql.Connection c = java.sql.DriverManager.getConnection("jdbc:duckdb:"); java.sql.Statement s = c.createStatement()) {
            s.execute("CREATE TABLE traffic_captures (recording_id VARCHAR, seq BIGINT, uri VARCHAR, method VARCHAR, status SMALLINT, client_ip VARCHAR)");
            s.execute(GeoIp.TABLE);
            s.execute("INSERT INTO traffic_captures VALUES ('r', 1, '/a', 'GET', 200, '91.128.103.196'), ('r', 2, '/b', 'GET', 200, '8.8.8.8'),"
                    + " ('r', 3, '/c', 'GET', 200, '10.0.0.7')");
            s.execute("INSERT INTO ip_geo VALUES ('91.128.103.196', 'SE', 'Sweden', 'Stockholm County', 'Kista', 59.4, 17.9, 'Tele2', 0, NULL),"
                    + " ('8.8.8.8', 'US', 'United States', 'Virginia', 'Ashburn', 39.0, -77.5, 'Google', 0, NULL)");
            for (String[] t : new String[][]{{"kista", "1"}, {"se", "1"}, {"united", "2"}, {"10.0", "3"}, {"8.8.8.8", "2"}, {"50%", ""}}) {
                java.util.List<Object> args = new java.util.ArrayList<>(java.util.List.of("r"));
                String sql = "SELECT seq FROM traffic_captures LEFT JOIN ip_geo g ON g.ip = client_ip WHERE recording_id = ?"
                        + TrafficRoute.filters(java.util.Map.of("client", t[0]), args) + " ORDER BY seq";
                try (java.sql.PreparedStatement ps = c.prepareStatement(sql)) {
                    for (int i = 0; i < args.size(); i++) ps.setObject(i + 1, args.get(i));
                    StringBuilder got = new StringBuilder();
                    try (java.sql.ResultSet rs = ps.executeQuery()) { while (rs.next()) got.append(rs.getLong(1)); }
                    assertEquals(t[0], t[1], got.toString());
                }
            }
        }
    }

    @Test
    public void sendErrorsInWords() {
        assertEquals("Couldn't connect to http://x:9/a: nothing is listening there, or a firewall blocks it.",
                TrafficReplayer.sendError(new java.net.ConnectException(), "http://x:9/a", 30));
        assertEquals("No answer from http://x/a within 5 s.", TrafficReplayer.sendError(new java.net.http.HttpTimeoutException("t"), "http://x/a", 5));
        assertEquals("The host in http://nope/a doesn't resolve.",
                TrafficReplayer.sendError(new java.io.IOException(new java.nio.channels.UnresolvedAddressException()), "http://nope/a", 5));
    }
}
