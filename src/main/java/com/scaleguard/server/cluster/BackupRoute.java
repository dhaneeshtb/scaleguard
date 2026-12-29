package com.scaleguard.server.cluster;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.utils.JSON;

import java.text.SimpleDateFormat;
import java.util.Base64;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Backup and restore of the whole configuration ({@link ConfigBackup}). The zip travels base64-encoded in JSON, like
 * every other admin API body:
 * <pre>
 *   GET  /backup           {"filename", "size", "data"}          download
 *   POST /backup/inspect   {"data"}  -> what the backup holds    nothing changes
 *   POST /backup/restore   {"data"}  -> what was restored        replaces the configuration
 * </pre>
 */
public class BackupRoute implements RequestRoute {

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) throws Exception {
        String[] parts = Slashes.trim(uri).split("/");
        String action = parts.length > 1 ? parts[1] : "";
        boolean get = "get".equalsIgnoreCase(method), post = "post".equalsIgnoreCase(method);
        if (get && action.isEmpty()) {
            return RequestRoutingResponse.later(() -> {
                byte[] zip = ConfigBackup.export();
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("filename", "scaleguard-backup-" + new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date()) + ".zip");
                out.put("size", zip.length);
                out.put("data", Base64.getEncoder().encodeToString(zip));
                return RequestRoutingResponse.succes(JSON.toString(out));
            });
        }
        if (post && ("inspect".equals(action) || "restore".equals(action))) {
            byte[] zip;
            try {
                JsonNode b = JSON.parse(body);
                zip = Base64.getDecoder().decode(b.path("data").asText(""));
            } catch (Exception e) {
                return error(400, "Send the backup as {\"data\": \"<base64 of the zip>\"}.");
            }
            if (zip.length == 0) return error(400, "The backup file is empty.");
            boolean restore = "restore".equals(action);
            return RequestRoutingResponse.later(() -> {
                try {
                    return RequestRoutingResponse.succes(JSON.toString(restore ? ConfigBackup.restore(zip) : ConfigBackup.inspect(zip)));
                } catch (IllegalArgumentException e) {
                    return error(400, e.getMessage());
                } catch (Exception e) {
                    return error(500, e.getMessage() == null ? e.toString() : e.getMessage());
                }
            });
        }
        return error(404, "Unknown backup action.");
    }

    private static RequestRoutingResponse error(int status, String msg) {
        return RequestRoutingResponse.response(status, JSON.toString(Map.of("message", msg)));
    }
}
