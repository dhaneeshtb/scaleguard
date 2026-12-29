package com.scaleguard.server.s3proxy;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.analytics.AccessLogStore;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;
import com.scaleguard.server.http.utils.Slashes;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Admin API for the S3 proxy (docs/S3_PROXY.md). No answer ever holds a bucket's secret; a partner key's secret is in
 * the answer to its creation only.
 * <pre>
 * GET    /s3proxy                       connections, shares, keys and the addresses partners use
 * POST   /s3proxy/connections           create, or change with "id"      DELETE /s3proxy/connections/{id}
 * POST   /s3proxy/shares                create or change (by "name")     DELETE /s3proxy/shares/{name}
 * POST   /s3proxy/shares/{name}/test    lists one name in the real bucket with the saved credentials
 * POST   /s3proxy/keys                  create → {"key", "secret"}
 * POST   /s3proxy/keys/{id}/oauth       OAuth credentials for the partner in one step → {"oauth": {"client_id", "client_secret", "token_path"}}
 * POST   /s3proxy/keys/{id}             change label, grants, expires, enabled     DELETE /s3proxy/keys/{id}
 * POST   /s3proxy/routes                {"url", "share"?}: a new route whose target is the storage (one share, or all)
 * POST   /s3proxy/routes/{sourceId}/certificate   switches automatic certificates on for the route and requests one
 * POST   /s3proxy/attach                {"sourceId", "share"?}: makes the storage (one share, or all) the target of an existing route
 * POST   /s3proxy/detach                {"sourceId"}: the route stops serving the storage (back to its earlier target when one is known)
 * POST   /s3proxy/settings               {"sftpPort"}: the SFTP and SCP listener; 0 = off
 * GET    /s3proxy/activity?key=&share=  the latest requests of partners (from the access log)
 * </pre>
 * The address itself is a route whose target has the scheme s3: POST /config/quickmapping {"sourceURL", "name", "s3proxy": true}.
 */
public class S3ProxyRoute implements RequestRoute {

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    private static RequestRoutingResponse ok(Object o) throws Exception {
        return RequestRoutingResponse.succes(S3ProxyStore.JSON.writeValueAsString(o));
    }

    private static RequestRoutingResponse err(int status, String msg) {
        return RequestRoutingResponse.response(status, S3ProxyStore.JSON.createObjectNode().put("message", msg).toString());
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) throws Exception {
        String[] p = Slashes.trim(uri.split("\\?")[0]).split("/");
        String m = method.toUpperCase(), a = p.length > 1 ? p[1] : "", b = p.length > 2 ? p[2] : "", c = p.length > 3 ? p[3] : "";
        boolean get = m.equals("GET"), post = m.equals("POST"), delete = m.equals("DELETE");
        S3ProxyStore store = S3ProxyStore.get();
        JsonNode in;
        try {
            in = body == null || body.isBlank() ? S3ProxyStore.JSON.createObjectNode() : S3ProxyStore.JSON.readTree(body);
        } catch (java.io.IOException e) {
            return err(400, "invalid JSON");
        }
        try {
            if (a.isEmpty() && get) return ok(overview(store));
            if (a.equals("connections")) {
                if (post && b.isEmpty()) {
                    // an SFTP server is asked for its host key on the first save: not on the I/O thread
                    return RequestRoutingResponse.later(() -> {
                        try {
                            store.saveConnection(in);
                            return ok(overview(store));
                        } catch (IllegalArgumentException | java.io.IOException e) {
                            return err(400, e.getMessage());
                        }
                    });
                }
                if (delete && !b.isEmpty()) store.deleteConnection(b);
                else return err(404, "not found");
                return ok(overview(store));
            }
            if (a.equals("shares")) {
                if (post && c.equals("test")) {
                    S3ProxyStore.Share share = store.share(b);
                    Store files = share == null ? null : store.files(share);
                    if (files == null) return err(404, "share not found, or its storage has no saved login");
                    return RequestRoutingResponse.later(() -> {
                        try {
                            files.list("");
                            return ok(Map.of("ok", true));
                        } catch (java.io.IOException e) {
                            return err(400, e.getMessage() == null ? "the storage could not be reached" : e.getMessage());
                        }
                    });
                }
                if (post && b.isEmpty()) store.saveShare(in);
                else if (delete && !b.isEmpty() && c.isEmpty()) {
                    if (routes().stream().anyMatch(r -> b.equals(r.get("share")))) return err(409, "an address still serves this share; delete that route first");
                    store.deleteShare(b);
                }
                else return err(404, "not found");
                return ok(overview(store));
            }
            if (a.equals("keys")) {
                if (post && b.isEmpty()) {
                    Map<String, Object> created = store.createKey(in);
                    Map<String, Object> o = overview(store);
                    o.putAll(created);
                    return ok(o);
                }
                if (post && c.equals("oauth")) return RequestRoutingResponse.later(() -> {
                    try {
                        return ok(oauth(store, b));
                    } catch (IllegalArgumentException e) {
                        return err(400, e.getMessage());
                    }
                });
                if (post) store.updateKey(b, in);
                else if (delete && !b.isEmpty()) store.deleteKey(b);
                else return err(404, "not found");
                return ok(overview(store));
            }
            if (a.equals("routes") && post && c.equals("certificate")) {
                // asks for the route's certificate (again): switches automatic certificates on for it and starts the order
                SourceSystem src = route(b);
                if (src == null) return err(404, "route not found");
                if (!"https".equalsIgnoreCase(src.getScheme())) return err(400, "only https routes have a certificate");
                src.setAutoProcure(true);
                com.scaleguard.server.http.router.ConfigManager.update(src);
                com.scaleguard.server.certificates.CertificateJobs.issue(src);
                return ok(overview(store));
            }
            if (a.equals("routes") && post) {
                // a new route with the storage as its target; like the other storage routes, it accepts the OAuth app they use
                String url = in.path("url").asText("").trim(), share = in.path("share").asText("");
                if (!url.matches("https?://[A-Za-z0-9.-]+(:\\d{1,5})?(/[A-Za-z0-9._~/-]*)?")) return err(400, "enter the address as https://host");
                com.fasterxml.jackson.databind.node.ObjectNode q = S3ProxyStore.JSON.createObjectNode().put("sourceURL", url).put("s3proxy", true)
                        .put("name", "storage-" + (share.isEmpty() ? "all" : share) + "-" + java.net.URI.create(url).getHost());
                if (!share.isEmpty()) q.put("share", share);
                String id;
                try {
                    id = com.scaleguard.server.http.router.QuickSystemMapper.mapSystem(q).path("sourceSystem").path("id").asText();
                } catch (RuntimeException e) {
                    return err(400, e.getMessage() == null ? "the route could not be created" : e.getMessage());
                }
                sameApp(id);
                return ok(overview(store));
            }
            if (a.equals("attach") && post) {
                // an existing route gets the storage as its target: everything else set on the route stays as it is
                String share = in.path("share").asText("");
                if (!share.isEmpty() && !store.hasShare(share)) return err(404, "share not found");
                SourceSystem src = RouteTable.getInstance().getSourceSystsems().stream().filter(x -> x.getId() != null && x.getId().equals(in.path("sourceId").asText())).findFirst().orElse(null);
                if (src == null) return err(404, "route not found");
                String host = share.isEmpty() ? S3ProxyStore.ALL : share;
                TargetSystem target = RouteTable.getInstance().getTargetSystems().values().stream()
                        .filter(t -> "s3".equalsIgnoreCase(t.getScheme()) && host.equals(t.getHost())).findFirst().orElse(null);
                if (target == null) {
                    target = new TargetSystem();
                    target.setName("s3: " + (share.isEmpty() ? "storage" : share));
                    target.setGroupId("storage-" + host);
                    target.setScheme("s3");
                    target.setHost(host);
                    com.scaleguard.server.http.router.ConfigManager.update(target);
                }
                // what the route pointed at is kept, so "disassociate" can put it back
                TargetSystem before = src.getTarget() == null ? null : RouteTable.getInstance().getTargetSystems().get(src.getTarget());
                if (before != null && !"s3".equalsIgnoreCase(before.getScheme())) store.previousTarget(src.getId(), src.getTarget(), true);
                src.setTarget(target.getGroupId());
                com.scaleguard.server.http.router.ConfigManager.update(src);
                sameApp(src.getId());
                return ok(overview(store));
            }
            if (a.equals("detach") && post) {
                // the route stops serving the storage: back to the target it had before, or left without one (it then answers nothing until it gets a target or is deleted)
                SourceSystem src = route(in.path("sourceId").asText());
                TargetSystem now = src == null || src.getTarget() == null ? null : RouteTable.getInstance().getTargetSystems().get(src.getTarget());
                if (src == null || now == null || !"s3".equalsIgnoreCase(now.getScheme())) return err(404, "that route is not associated with the storage");
                String before = store.previousTarget(src.getId(), null, false);
                boolean back = before != null && RouteTable.getInstance().getTargetSystems().containsKey(before);
                src.setTarget(back ? before : "");
                // the OAuth app the storage put on the route goes too; one the route had of its own stays
                if (store.previousTarget("app:" + src.getId(), null, false) != null) src.setSecappid("");
                com.scaleguard.server.http.router.ConfigManager.update(src);
                store.previousTarget(src.getId(), null, true);
                store.previousTarget("app:" + src.getId(), null, true);
                return ok(overview(store));
            }
            if (a.equals("settings") && post) {
                store.saveSettings(in);
                return ok(overview(store));
            }
            if (a.equals("activity") && get) {
                String key = param(uri, "key"), share = param(uri, "share");
                // the handler writes "s3:{share} {key id}" as the backend of each request
                if (!key.matches("[A-Z0-9]*") || !share.matches("[a-z0-9.-]*")) return err(400, "bad filter");
                String like = "s3:" + (share.isEmpty() ? "%" : share) + " " + (key.isEmpty() ? "%" : key);
                return RequestRoutingResponse.later(() -> ok(AccessLogStore.getInstance().query(
                        "SELECT ts_ms, client_ip, method, path, status, bytes_in, bytes_out, backend FROM access_log_raw WHERE outcome = 's3' AND backend LIKE ? ORDER BY ts_ms DESC LIMIT 200",
                        List.of(like), 200, 20).toMap()));
            }
        } catch (IllegalArgumentException e) {
            return err(400, e.getMessage());
        }
        return err(404, "not found");
    }

    private static String param(String uri, String name) {
        int q = uri.indexOf('?');
        if (q >= 0) for (String[] p : SigV4.query(uri.substring(q + 1))) if (p[0].equals(name)) return p[1];
        return "";
    }

    private static Map<String, Object> overview(S3ProxyStore store) {
        S3ProxyStore.State s = store.state();
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("connections", s.connections);
        o.put("shares", s.shares);
        o.put("keys", s.keys);
        o.put("rights", S3ProxyStore.RIGHTS);
        // the SSH classes stay unloaded on servers that never switched SFTP on
        Map<String, Object> sftp = new LinkedHashMap<>();
        sftp.put("port", s.sftpPort);
        sftp.put("running", s.sftpPort > 0 && SftpGate.port() == s.sftpPort);
        sftp.put("fingerprint", s.sftpPort > 0 ? SftpGate.fingerprint() : null);
        o.put("sftp", sftp);
        List<Map<String, String>> clients = new ArrayList<>();
        com.scaleguard.server.application.ClientInfo.get().values().forEach(c -> clients.add(Map.of("clientid", String.valueOf(c.getClientid()), "name", String.valueOf(c.getName()))));
        o.put("oauthClients", clients);
        List<Map<String, String>> endpoints = routes();
        o.put("endpoints", endpoints);
        // every route, for "use an existing route": id, name and where it points now
        List<Map<String, String>> all = new ArrayList<>();
        for (SourceSystem src : RouteTable.getInstance().getSourceSystsems()) {
            if (src.getId() == null || endpoints.stream().anyMatch(e -> e.get("sourceId").equals(src.getId()))) continue;
            TargetSystem t = src.getTarget() == null ? null : RouteTable.getInstance().getTargetSystems().get(src.getTarget());
            all.add(Map.of("sourceId", src.getId(), "name", String.valueOf(src.getName()), "host", src.getHost() + (src.getBasePath() == null || src.getBasePath().equals("/") ? "" : src.getBasePath()),
                    "target", t == null ? "" : String.valueOf(t.getName())));
        }
        o.put("routes", all);
        return o;
    }

    /** A route that asks for no tokens yet takes the app the other storage routes ask for, so OAuth credentials made earlier work on it. */
    private static void sameApp(String sourceId) throws Exception {
        List<Map<String, String>> routes = routes();
        String app = routes.stream().map(r -> r.get("app")).filter(x -> !x.isEmpty()).findFirst().orElse(null);
        boolean none = routes.stream().anyMatch(r -> r.get("sourceId").equals(sourceId) && r.get("app").isEmpty());
        if (app != null && none) setApp(sourceId, app);
    }

    /** Sets the OAuth app a route asks tokens for, on the route itself, and saves the route. */
    private static void setApp(String sourceId, String app) throws Exception {
        SourceSystem src = route(sourceId);
        if (src == null) return;
        // noted, so that disassociating the route takes the app off again and the route is as it was
        if (src.getSecappid() == null || src.getSecappid().isEmpty()) S3ProxyStore.get().previousTarget("app:" + sourceId, "set", true);
        src.setSecappid(app);
        com.scaleguard.server.http.router.ConfigManager.update(src);
    }

    private static SourceSystem route(String sourceId) {
        return RouteTable.getInstance().getSourceSystsems().stream().filter(x -> x.getId() != null && x.getId().equals(sourceId)).findFirst().orElse(null);
    }

    /** The addresses: routes whose target is the storage (scheme s3), with the share each is tied to ("" = all shares). */
    private static List<Map<String, String>> routes() {
        List<Map<String, String>> endpoints = new ArrayList<>();
        for (SourceSystem src : RouteTable.getInstance().getSourceSystsems()) {
            TargetSystem t = src.getTarget() == null ? null : RouteTable.getInstance().getTargetSystems().get(src.getTarget());
            if (t == null || !"s3".equalsIgnoreCase(t.getScheme())) continue;
            boolean usual = "https".equals(src.getScheme()) && "443".equals(src.getPort()) || "http".equals(src.getScheme()) && "80".equals(src.getPort());
            String base = src.getBasePath() == null || src.getBasePath().equals("/") ? "" : Slashes.trimEnd(src.getBasePath());
            Map<String, String> e = new LinkedHashMap<>();
            e.put("sourceId", String.valueOf(src.getId()));
            e.put("name", String.valueOf(src.getName()));
            e.put("url", src.getScheme() + "://" + src.getHost() + (usual ? "" : ":" + src.getPort()) + base);
            e.put("share", t.getHost() == null || t.getHost().equals(S3ProxyStore.ALL) ? "" : t.getHost());
            e.put("app", src.getSecappid() == null ? "" : src.getSecappid());
            String before = S3ProxyStore.get().state().previousTargets == null ? null : S3ProxyStore.get().state().previousTargets.get(src.getId());
            TargetSystem prev = before == null ? null : RouteTable.getInstance().getTargetSystems().get(before);
            e.put("previous", prev == null ? "" : String.valueOf(prev.getName()));
            if ("https".equalsIgnoreCase(src.getScheme())) {
                // where its certificate stands, so a route without one is seen here and not only in a browser warning
                Map<String, Object> cert = com.scaleguard.server.certificates.CertificateJobs.progress(src.getHost());
                e.put("certificate", String.valueOf(cert.get("state")));
                e.put("certificateMessage", String.valueOf(cert.get("message")));
                e.put("autoCertificate", String.valueOf(src.isAutoProcure()));
            }
            endpoints.add(e);
        }
        return endpoints;
    }

    /**
     * OAuth credentials for a partner in one step: an OAuth client for it (a new secret when it has one already), in the
     * app the storage addresses ask tokens for, and those addresses set to accept that app's tokens. The secret is in
     * this answer only.
     */
    private static Map<String, Object> oauth(S3ProxyStore store, String keyId) throws Exception {
        S3ProxyStore.Key k = store.key(keyId);
        if (k == null) throw new IllegalArgumentException("key not found");
        List<Map<String, String>> routes = routes();
        String appId = routes.stream().map(r -> r.get("app")).filter(x -> !x.isEmpty()).findFirst().orElse(null);
        com.scaleguard.server.application.ClientInfo.WrappeClientInfoRecord client = k.oauthClient == null || k.oauthClient.isEmpty() ? null
                : com.scaleguard.server.application.ClientInfo.byClientId(k.oauthClient);
        String secret;
        if (client != null) {
            appId = client.getAppid();
            secret = com.scaleguard.server.application.ClientInfo.rotateSecret(client.getId());
        } else {
            if (appId == null || com.scaleguard.server.application.Application.getAppId(appId) == null)
                appId = com.scaleguard.server.application.Application.add("Storage Manager", "Access to shared storage").getId();
            Map.Entry<com.scaleguard.server.application.ClientInfo.WrappeClientInfoRecord, String> made = com.scaleguard.server.application.ClientInfo.create(
                    k.label, "Storage Manager: " + k.id, appId, null, 0, new com.scaleguard.server.application.ClientInfo.Meta());
            client = made.getKey();
            secret = made.getValue();
            store.updateKey(keyId, S3ProxyStore.JSON.createObjectNode().put("oauthClient", client.getClientid()));
        }
        // addresses that ask for no tokens yet now ask for this app's; one that asks for another app's is left as it is
        List<String> other = new ArrayList<>();
        for (Map<String, String> r : routes) {
            if (r.get("app").isEmpty()) {
                setApp(r.get("sourceId"), appId);
            } else if (!r.get("app").equals(appId)) {
                other.add(r.get("url"));
            }
        }
        Map<String, Object> o = overview(store);
        Map<String, Object> cred = new LinkedHashMap<>();
        cred.put("label", k.label);
        cred.put("client_id", client.getClientid());
        cred.put("client_secret", secret);
        cred.put("token_path", com.scaleguard.server.security.oauth.OAuthSettings.get().pathPrefix + "/token");
        cred.put("otherApp", other);
        o.put("oauth", cred);
        return o;
    }
}
