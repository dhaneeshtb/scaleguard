package com.scaleguard.server.sites;

import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.cluster.ClusterManager;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.router.ConfigManager;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Admin API for hosted sites (docs/SITES.md).
 * <pre>
 * GET    /sites                   sites, GitHub and S3 status (never their keys)
 * POST   /sites                   create      GET|POST|DELETE /sites/{id}
 * POST   /sites/{id}/deploy       deploy the branch again
 * POST   /sites/{id}/live         {"deployId"} → serve that deploy (rollback)
 * POST   /sites/{id}/attach       {"sourceId"} → makes the site that route's target
 * POST   /sites/github/manifest   {"returnUrl","apiUrl","org"} → the form the browser posts to GitHub
 * POST   /sites/github/connect    {"code"}    DELETE /sites/github
 * GET    /sites/github/repos      POST /sites/github/detect {"repo","branch","rootDir"}
 * POST   /sites/s3                settings, tested before saving    DELETE /sites/s3
 * </pre>
 * The webhook, {@code POST /sites/github/webhook}, needs the raw body and is handled in DefaultResponseHandler.
 */
public class SiteRoute implements RequestRoute {

    public static final String WEBHOOK = "/sites/github/webhook";

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    /** Public: GitHub signs the body. The event only says where to look; what gets deployed is read from GitHub itself. */
    public static RequestRoutingResponse webhook(byte[] body, String signature) {
        GitHubApp app = Sites.get().github();
        if (app == null || !app.signed(body, signature)) return err(401, "bad signature");
        try {
            String repo = Sites.JSON.readTree(body).path("repository").path("full_name").asText("");
            if (!repo.isEmpty()) Sites.get().announced(repo);
        } catch (java.io.IOException e) {
            return err(400, "bad request");
        }
        return RequestRoutingResponse.succes("{}");
    }

    private static RequestRoutingResponse ok(Object o) throws Exception {
        return RequestRoutingResponse.succes(Sites.JSON.writeValueAsString(o));
    }

    private static RequestRoutingResponse err(int status, String msg) {
        return RequestRoutingResponse.response(status, Sites.JSON.createObjectNode().put("message", msg).toString());
    }

    /** Work that talks to GitHub or S3 runs off the I/O thread; what the user can fix comes back as a 400 with the reason. */
    private static RequestRoutingResponse later(Callable<Object> work) {
        return RequestRoutingResponse.later(() -> {
            try {
                return ok(work.call());
            } catch (IllegalArgumentException | java.io.IOException e) {
                return err(400, e.getMessage() == null ? e.toString() : e.getMessage());
            }
        });
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) throws Exception {
        String[] p = uri.split("\\?")[0].replaceAll("^/+|/+$", "").split("/");
        String m = method.toUpperCase(), a = p.length > 1 ? p[1] : "", b = p.length > 2 ? p[2] : "";
        boolean get = m.equals("GET"), post = m.equals("POST"), delete = m.equals("DELETE");
        Sites sites = Sites.get();
        JsonNode in;
        try {
            in = body == null || body.isBlank() ? Sites.JSON.createObjectNode() : Sites.JSON.readTree(body);
        } catch (java.io.IOException e) {
            return err(400, "invalid JSON");
        }
        if (a.isEmpty()) {
            if (get) return ok(overview(sites));
            if (post) return save(sites, null, in);
        } else if (a.equals("github")) {
            if (delete && b.isEmpty()) return later(() -> { sites.disconnectGitHub(); return overview(sites); });
            if (post && b.equals("manifest")) {
                try {
                    return ok(GitHubApp.manifest(in.path("returnUrl").asText(), in.path("apiUrl").asText(), in.path("org").asText("")));
                } catch (IllegalArgumentException e) {
                    return err(400, e.getMessage());
                }
            }
            if (post && b.equals("connect")) return later(() -> { sites.connectGitHub(in.path("code").asText()); return overview(sites); });
            if (sites.github() == null) return err(409, "connect GitHub first");
            if (get && b.equals("repos")) return later(() -> Map.of("repos", sites.github().repositories()));
            if (post && b.equals("detect")) return later(() -> detect(sites.github(), in));
        } else if (a.equals("s3") && b.isEmpty()) {
            if (post) return later(() -> { sites.saveS3(Sites.JSON.treeToValue(in, S3Client.Config.class)); return overview(sites); });
            if (delete) return later(() -> { sites.deleteS3(); return overview(sites); });
        } else {
            SiteDef d = sites.find(a);
            if (d == null) return err(404, "site not found");
            if (b.isEmpty()) {
                if (get) return ok(detail(d));
                if (post) return save(sites, a, in);
                if (delete) {
                    List<Map<String, String>> used = routes(a);
                    if (!used.isEmpty()) return err(409, "still used by route " + used.get(0).get("host") + used.get(0).get("path") + "; point it at another target or delete it first");
                    return later(() -> { sites.delete(a); return overview(sites); });
                }
            } else if (post && b.equals("deploy")) {
                if (sites.github() == null) return err(409, "connect GitHub first");
                sites.check(a, true);
                return ok(Map.of());
            } else if (post && b.equals("live")) {
                return later(() -> { sites.rollTo(a, in.path("deployId").asText()); return detail(sites.find(a)); });
            } else if (post && b.equals("attach")) {
                SourceSystem src = RouteTable.getInstance().getSourceSystsems().stream().filter(s -> s.getId() != null && s.getId().equals(in.path("sourceId").asText())).findFirst().orElse(null);
                if (src == null) return err(404, "route not found");
                src.setTarget(target(d).getGroupId());
                ConfigManager.update(src);
                return ok(detail(d));
            }
        }
        return err(404, "unknown sites endpoint");
    }

    private static RequestRoutingResponse save(Sites sites, String id, JsonNode in) {
        return later(() -> detail(sites.save(id, Sites.JSON.treeToValue(in, SiteDef.class))));
    }

    private static Map<String, Object> overview(Sites sites) {
        Map<String, Object> o = new LinkedHashMap<>(), gh = new LinkedHashMap<>(), s3 = new LinkedHashMap<>();
        GitHubApp app = sites.github();
        gh.put("connected", app != null);
        if (app != null) {
            gh.put("owner", app.config.owner);
            gh.put("url", app.config.url);
            gh.put("webhook", app.config.webhook);
        }
        S3Client.Config c = sites.s3();
        s3.put("configured", c != null);
        if (c != null) {
            s3.put("endpoint", c.endpoint);
            s3.put("region", c.region);
            s3.put("bucket", c.bucket);
            s3.put("prefix", c.prefix);
            s3.put("accessKey", c.accessKey);
        }
        o.put("github", gh);
        o.put("s3", s3);
        o.put("clustered", ClusterManager.enabled());
        o.put("sites", sites.all().stream().map(SiteRoute::detail).toList());
        return o;
    }

    private static Map<String, Object> detail(SiteDef d) {
        Map<String, Object> o = Sites.JSON.convertValue(d, new com.fasterxml.jackson.core.type.TypeReference<LinkedHashMap<String, Object>>() {});
        o.put("routes", routes(d.id));
        return o;
    }

    private static Map<String, Object> detect(GitHubApp app, JsonNode in) throws Exception {
        SiteDef d = new SiteDef();
        d.name = "x";
        d.repo = in.path("repo").asText();
        d.branch = in.path("branch").asText("main");
        d.rootDir = in.path("rootDir").asText("");
        String bad = d.validate();
        if (bad != null) throw new IllegalArgumentException(bad);
        String ref = "?ref=" + GitHubApp.enc(d.branch), dir = d.rootDir.isEmpty() ? "" : "/" + GitHubApp.encPath(d.rootDir);
        Set<String> names = new HashSet<>();
        for (JsonNode f : app.repo("GET", d.repo, "/contents" + dir + ref, null)) names.add(f.path("name").asText());
        String pkg = null;
        if (names.contains("package.json")) {
            pkg = new String(java.util.Base64.getMimeDecoder().decode(app.repo("GET", d.repo, "/contents" + dir + "/package.json" + ref, null).path("content").asText()), java.nio.charset.StandardCharsets.UTF_8);
        }
        return SiteBuild.detect(names, pkg);
    }

    /** Routes whose target is this site. */
    private static List<Map<String, String>> routes(String siteId) {
        List<Map<String, String>> out = new ArrayList<>();
        RouteTable t = RouteTable.getInstance();
        for (SourceSystem s : t.getSourceSystsems()) {
            TargetSystem ts = s.getTarget() == null ? null : t.getTargetSystems().get(s.getTarget());
            if (ts == null || !"site".equalsIgnoreCase(ts.getScheme()) || !siteId.equals(ts.getHost())) continue;
            Map<String, String> r = new LinkedHashMap<>();
            r.put("sourceId", s.getId());
            r.put("name", s.getName());
            r.put("scheme", s.getScheme());
            r.put("host", s.getHost());
            r.put("port", s.getPort());
            r.put("path", s.getBasePath() == null ? "" : s.getBasePath());
            out.add(r);
        }
        return out;
    }

    /** The target that serves this site (scheme site, host = its id), created the first time it is needed. */
    private static TargetSystem target(SiteDef d) {
        TargetSystem target = RouteTable.getInstance().getTargetSystems().values().stream()
                .filter(t -> "site".equalsIgnoreCase(t.getScheme()) && d.id.equals(t.getHost())).findFirst().orElse(null);
        if (target == null) {
            target = new TargetSystem();
            target.setName("site: " + d.name);
            target.setGroupId("site-" + d.id);
            target.setScheme("site");
            target.setHost(d.id);
            ConfigManager.update(target);
        }
        return target;
    }

    /** For quick mapping: the site's name, or an error when it doesn't exist. */
    public static String nameOf(String siteId) {
        SiteDef d = Sites.get().find(siteId);
        if (d == null) throw new IllegalArgumentException("site " + siteId + " not found");
        return d.name;
    }
}
