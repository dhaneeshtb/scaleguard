package com.scaleguard.server.sites;

import com.scaleguard.server.http.utils.Slashes;
import com.fasterxml.jackson.databind.JsonNode;
import com.scaleguard.server.cluster.ClusterManager;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.router.ConfigManager;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;
import com.scaleguard.server.system.SystemAdapter;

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
 * GET    /sites/domain            where default addresses live ({name}.{system hostname}) and whether their DNS works
 * POST   /sites/{id}/upload       {"uploadId","offset","data","name"} → one base64 part of a zip; "name" with the last one publishes it
 * POST   /sites/{id}/address      {"subdomain"} → serves the site at {subdomain}.{system hostname}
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
        String[] p = Slashes.trim(uri.split("\\?")[0]).split("/");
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
        } else if (a.equals("domain") && get) {
            return later(SiteRoute::domainStatus);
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
                    List<Map<String, String>> used = new ArrayList<>(routes(a));
                    List<SourceSystem> own = RouteTable.getInstance().getSourceSystsems().stream().filter(s -> (DEFAULT + a).equals(s.getGroupId())).toList();
                    used.removeIf(r -> own.stream().anyMatch(s -> r.get("sourceId").equals(s.getId())));       // default addresses go with the site
                    if (!used.isEmpty()) return err(409, "still used by route " + used.get(0).get("host") + used.get(0).get("path") + "; point it at another target or delete it first");
                    return later(() -> {
                        for (SourceSystem s : own) if (targets(s, a)) ConfigManager.update("sourcesystems", "delete", new String[]{s.getId()}, null);
                        TargetSystem made = RouteTable.getInstance().getTargetSystems().get("site-" + a);      // made by target(), unused now
                        if (made != null) ConfigManager.update("targetsystems", "delete", new String[]{made.getId()}, null);
                        sites.delete(a);
                        return overview(sites);
                    });
                }
            } else if (post && b.equals("upload")) {
                return later(() -> {
                    sites.upload(a, in.path("uploadId").asText(), in.path("offset").asLong(), in.path("data").binaryValue(), in.hasNonNull("name") ? in.get("name").asText() : null);
                    return Map.of();
                });
            } else if (post && b.equals("address")) {
                return later(() -> { addDefaultAddress(d, in.path("subdomain").asText()); return detail(d); });
            } else if (post && b.equals("deploy")) {
                if (d.uploaded()) return err(409, "upload a zip to publish a new version");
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
        return later(() -> {
            String sub = id == null ? in.path("subdomain").asText("") : "";
            if (!sub.isBlank()) defaultHost(sub);      // a name that can't be used is reported before the site exists
            SiteDef d = sites.save(id, Sites.JSON.treeToValue(in, SiteDef.class));
            if (!sub.isBlank()) addDefaultAddress(d, sub);
            return detail(d);
        });
    }

    // ------------------------------------------------------------------ default addresses: {name}.{system hostname}

    /** Marks the routes made here (group id), so they are deleted with their site. */
    private static final String DEFAULT = "site-default-";

    /** The domain default addresses are under: the system hostname, or null when there is none (or it is an IP address). */
    static String domain(String systemHost) {
        String h = systemHost == null ? "" : systemHost.trim().toLowerCase();
        return h.equals("localhost") || h.matches("([a-z0-9]([a-z0-9-]*[a-z0-9])?\\.)+[a-z][a-z0-9-]*") ? h : null;
    }

    static String host(String subdomain, String domain) {
        String s = subdomain.trim().toLowerCase();
        if (domain == null) throw new IllegalArgumentException("set the system hostname first (System, top right)");
        if (!s.matches("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")) throw new IllegalArgumentException("use letters, numbers and dashes for the address (max 63)");
        return s + "." + domain;
    }

    private static String defaultHost(String subdomain) {
        String host = host(subdomain, domain(SystemAdapter.savedHostName()));
        if (RouteTable.getInstance().getSourceSystsems().stream().anyMatch(s -> host.equalsIgnoreCase(s.getHost()))) throw new IllegalArgumentException(host + " is already used by another route");
        return host;
    }

    private static synchronized void addDefaultAddress(SiteDef d, String subdomain) {
        String host = defaultHost(subdomain);
        boolean local = host.endsWith(".localhost");      // trying it out on this machine: no certificate possible, whatever port the server has
        SourceSystem s = new SourceSystem();
        s.setName(host);
        s.setGroupId(DEFAULT + d.id);
        s.setScheme(local ? "http" : "https");
        s.setHost(host);
        s.setPort(local ? System.getProperty("port", "80") : "443");
        s.setBasePath("/");
        s.setAutoProcure(!local);
        s.setTarget(target(d).getGroupId());
        ConfigManager.update(s);
    }

    /** One wildcard DNS record covers every default address, so any name under the domain tells whether it is there. */
    private static Map<String, Object> domainStatus() {
        String domain = domain(SystemAdapter.savedHostName());
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("domain", domain);
        o.put("ready", domain != null && (domain.equals("localhost") || SystemAdapter.dnsProblem("scaleguard-check." + domain) == null));
        return o;
    }

    private static boolean targets(SourceSystem s, String siteId) {
        TargetSystem t = s.getTarget() == null ? null : RouteTable.getInstance().getTargetSystems().get(s.getTarget());
        return t != null && "site".equalsIgnoreCase(t.getScheme()) && siteId.equals(t.getHost());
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
        o.put("domain", domain(SystemAdapter.savedHostName()));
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
        String bad = d.uploaded() ? "choose a repository (owner/name)" : d.validate();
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
            if (!targets(s, siteId)) continue;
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
