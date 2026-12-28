package com.scaleguard.server.http.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.utils.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Records a Java Flight Recorder profile of a backend through the ScaleGuard agent on it (docs/LOAD_REPORTING.md). The server's
 * own administrator has to allow it there, and the secret they chose is asked for each time and not kept.
 */
final class ServerProfile {

    private static final Logger LOG = LoggerFactory.getLogger(ServerProfile.class);
    private static final int MAX_BYTES = 60_000_000;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).version(HttpClient.Version.HTTP_1_1).build();
    private static final Set<String> RUNNING = ConcurrentHashMap.newKeySet();

    private ServerProfile() {}

    static RequestRoutingResponse record(HostGroup hg, String body, RequestRoute.Caller caller) {
        JsonNode in = JSON.parse(body);
        int port = in == null ? 0 : in.path("port").asInt(), seconds = in == null ? 0 : in.path("seconds").asInt(30);
        String secret = in == null ? "" : in.path("secret").asText("");
        if (port < 1 || port > 65535) return message(400, "Enter the port the agent on that server listens on.");
        if (seconds < 1 || seconds > 60) return message(400, "A recording can be 1 to 60 seconds long.");
        if (secret.isEmpty()) return message(400, "Enter the secret that is set on that server.");
        String server = hg.getHost() + ":" + hg.getPort();
        if (!RUNNING.add(hg.getId())) return message(409, "A recording of " + server + " is already running.");
        LOG.info("Profile of {} for {} seconds, asked for by {} from {}", server, seconds, caller.user(), caller.ip());
        return RequestRoutingResponse.later(() -> {
            try {
                String time = String.valueOf(System.currentTimeMillis()), host = hg.getHost().contains(":") ? "[" + hg.getHost() + "]" : hg.getHost();
                HttpResponse<java.io.InputStream> r = HTTP.send(HttpRequest.newBuilder(URI.create("http://" + host + ":" + port + "/profile?seconds=" + seconds))
                        .timeout(Duration.ofSeconds(seconds + 60)).header("X-ScaleGuard-Time", time)
                        .header("X-ScaleGuard-Signature", sign(secret, time, seconds)).build(), HttpResponse.BodyHandlers.ofInputStream());
                try (java.io.InputStream data = r.body()) {
                    if (r.statusCode() == 403) return message(400, "The agent on " + server + " refused: the secret is wrong, or the clocks of the two servers differ by more than 5 minutes.");
                    if (r.statusCode() != 200) return message(502, "The agent on " + server + " couldn't record. The reason is in that server's log.");
                    byte[] recording = data.readNBytes(MAX_BYTES + 1);
                    if (recording.length > MAX_BYTES || recording.length < 4 || recording[0] != 'F' || recording[1] != 'L' || recording[2] != 'R')
                        return message(502, "What answered on port " + port + " of " + server + " isn't the ScaleGuard agent.");
                    LOG.info("Profile of {}: {} bytes", server, recording.length);
                    return new RequestRoutingResponse(recording, "application/octet-stream").header("Cache-Control", "no-store");
                }
            } catch (IOException e) {
                LOG.info("No profile of {}: {}", server, e.toString());
                return message(502, "Couldn't reach the agent on port " + port + " of " + server + ". Is profiling allowed there, and the port open to ScaleGuard?");
            } finally {
                RUNNING.remove(hg.getId());
            }
        });
    }

    static String sign(String secret, String time, int seconds) throws java.security.GeneralSecurityException {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal((time + "|" + seconds).getBytes(StandardCharsets.UTF_8)));
    }

    private static RequestRoutingResponse message(int status, String text) {
        return RequestRoutingResponse.response(status, JSON.toString(Map.of("message", text)));
    }
}
