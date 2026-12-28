package com.scaleguard.server.discovery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.cluster.ClusterManager;
import com.scaleguard.server.concurrent.VirtualThreads;
import com.scaleguard.server.http.reverse.RequestRoute;
import com.scaleguard.server.http.reverse.RequestRoutingResponse;
import com.scaleguard.server.http.router.ConfigManager;
import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.TargetSystem;
import com.scaleguard.server.http.utils.AppProperties;
import com.scaleguard.utils.JSON;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Routes from Docker labels (docs/DOCKER.md): a running container labelled {@code scaleguard.host=shop.example.com} gets a
 * route to itself, more containers with the same host share it, and it goes when they do. Off unless
 * {@code scaleguard.docker=true}; containers without the label are never touched, and neither are routes made by hand.
 * What it makes is named by the host ({@code dh-…} servers, {@code dt-…} target), so it finds its own work again after a restart.
 */
public final class DockerDiscovery implements RequestRoute {

    private static final Logger LOG = LoggerFactory.getLogger(DockerDiscovery.class);
    static final String LABEL = "scaleguard.host";

    record Server(String host, String port, String scheme) {}

    /** One public address and the containers behind it. */
    record Service(String host, String path, boolean https, List<Server> servers, List<String> containers) {
        String slug() {
            return (host + path).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        }
    }

    private static volatile Map<String, Object> status = Map.of("enabled", false);
    private static final Map<String, Long> goneSince = new HashMap<>();
    private static String lastError = "";

    static boolean enabled() {
        return "true".equalsIgnoreCase(AppProperties.get("scaleguard.docker")) || "true".equalsIgnoreCase(System.getenv("SCALEGUARD_DOCKER"));
    }

    private static String setting(String key, String otherwise) {
        String v = AppProperties.get(key);
        return v == null || v.isBlank() ? otherwise : v.trim();
    }

    public static void start() {
        if (!enabled()) return;
        String endpoint = setting("scaleguard.docker.host", "unix:///var/run/docker.sock");
        long pollMs = Math.max(1, Long.parseLong(setting("scaleguard.docker.pollSeconds", "5"))) * 1000;
        long removeMs = Math.max(0, Long.parseLong(setting("scaleguard.docker.removeAfterMinutes", "10"))) * 60_000;
        LOG.info("Docker discovery on: containers labelled {} at {} become routes", LABEL, endpoint);
        // shortcut: the list is asked for every few seconds; follow Docker's event stream when a start must show in under a second
        VirtualThreads.submit("docker-discovery", () -> {
            while (true) {
                try {
                    Thread.sleep(pollMs);
                    if (!ClusterManager.isLeader()) continue;      // one node writes the routes; the others get them like any change
                    JsonNode list = JSON.parse(get(endpoint, "/containers/json?filters=" + URLEncoder.encode("{\"label\":[\"" + LABEL + "\"],\"status\":[\"running\"]}", StandardCharsets.UTF_8)));
                    List<String> skipped = new ArrayList<>();
                    List<Service> wanted = parse(list, Files.exists(Path.of("/.dockerenv")), setting("scaleguard.docker.publishedHost", "127.0.0.1"), skipped);
                    sync(wanted, skipped, System.currentTimeMillis(), removeMs);
                    lastError = "";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {      // Docker is down or restarting: what exists stays as it is
                    String m = String.valueOf(e.getMessage() == null ? e : e.getMessage());
                    if (!m.equals(lastError)) LOG.warn("Docker discovery: {}", m);
                    lastError = m;
                    status = Map.of("enabled", true, "error", m, "checkedAt", System.currentTimeMillis());
                }
            }
        });
    }

    // ------------------------------------------------------------------ what Docker says

    /** The services the labelled containers ask for. {@code inContainer}: ScaleGuard itself runs in Docker and reaches containers by their own address. */
    static List<Service> parse(JsonNode containers, boolean inContainer, String publishedHost, List<String> skipped) {
        Map<String, Service> out = new LinkedHashMap<>();
        for (JsonNode c : containers) {
            JsonNode l = c.path("Labels");
            String name = c.path("Names").path(0).asText(c.path("Id").asText("")).replaceFirst("^/", "");
            String host = l.path(LABEL).asText("").trim().toLowerCase(Locale.ROOT), path = l.path("scaleguard.path").asText("/").trim();
            if (!host.matches("[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?") || !path.startsWith("/") || path.matches(".*[\\s?#].*")) {
                skipped.add(name + ": " + LABEL + " must be a host name, and scaleguard.path a path");
                continue;
            }
            List<Integer> open = new ArrayList<>();
            Map<Integer, Integer> published = new HashMap<>();
            for (JsonNode p : c.path("Ports")) {
                if (!"tcp".equals(p.path("Type").asText("tcp"))) continue;
                if (!open.contains(p.path("PrivatePort").asInt())) open.add(p.path("PrivatePort").asInt());
                if (p.path("PublicPort").asInt() > 0) published.putIfAbsent(p.path("PrivatePort").asInt(), p.path("PublicPort").asInt());
            }
            String asked = l.path("scaleguard.port").asText("").trim();
            if (!asked.isEmpty() && !asked.matches("\\d{1,5}") || asked.isEmpty() && open.size() != 1) {
                skipped.add(name + ": " + (asked.isEmpty() ? "it has " + (open.isEmpty() ? "no port" : "several ports") + ", so say which with the label scaleguard.port" : "scaleguard.port must be a number"));
                continue;
            }
            int port = asked.isEmpty() ? open.get(0) : Integer.parseInt(asked);
            String ip = "";
            for (JsonNode n : c.path("NetworkSettings").path("Networks")) if (ip.isEmpty()) ip = n.path("IPAddress").asText("");
            Server server;
            if (!inContainer && published.containsKey(port)) server = new Server(publishedHost, String.valueOf(published.get(port)), scheme(l));
            else if (!ip.isEmpty()) server = new Server(ip, String.valueOf(port), scheme(l));
            else {
                skipped.add(name + ": it has no network address ScaleGuard can reach");
                continue;
            }
            Service s = out.computeIfAbsent(host + " " + path, k -> new Service(host, path, "true".equalsIgnoreCase(l.path("scaleguard.https").asText()), new ArrayList<>(), new ArrayList<>()));
            if (!s.servers.contains(server)) s.servers.add(server);
            s.containers.add(name);
        }
        return new ArrayList<>(out.values());
    }

    private static String scheme(JsonNode labels) {
        return "https".equalsIgnoreCase(labels.path("scaleguard.scheme").asText()) ? "https" : "http";
    }

    // ------------------------------------------------------------------ making it so

    private static JsonNode config(String type, String method, String id, ObjectNode body) throws Exception {
        return ConfigManager.update(type, method, new String[]{"config", type, id}, body == null ? "" : body.toString());
    }

    private static String bare(String host) {
        return host == null ? "" : host.split(":")[0].trim().toLowerCase(Locale.ROOT);
    }

    /**
     * Brings routes in line with the containers. Servers follow at once; a route whose containers are all gone keeps its
     * settings for {@code removeMs} (a deploy or restart must not lose a firewall or rate limit set on it) and is then removed.
     */
    static synchronized void sync(List<Service> wanted, List<String> skipped, long now, long removeMs) throws Exception {
        RouteTable rt = RouteTable.getInstance();
        List<Map<String, Object>> routes = new ArrayList<>();
        Map<String, Service> bySlug = new LinkedHashMap<>();
        for (Service s : wanted) bySlug.put(s.slug(), s);
        for (Service s : bySlug.values()) {
            String hg = "dh-" + s.slug(), tg = "dt-" + s.slug();
            SourceSystem mine = rt.getSourceSystsems().stream().filter(x -> tg.equals(x.getTarget())).findFirst().orElse(null);
            boolean taken = mine == null && rt.getSourceSystsems().stream().anyMatch(x -> s.host.equals(bare(x.getHost())) && s.path.equals(x.getBasePath() == null || x.getBasePath().isEmpty() ? "/" : x.getBasePath()));
            if (taken) {
                skipped.add(String.join(", ", s.containers) + ": " + s.host + s.path + " already has a route made by hand, which is left as it is");
                continue;
            }
            goneSince.remove(s.slug());
            List<HostGroup> current = rt.getHostGroups().stream().filter(h -> hg.equals(h.getGroupId())).toList();
            for (Server v : s.servers) {
                if (current.stream().anyMatch(h -> v.host.equals(h.getHost()) && v.port.equals(h.getPort()))) continue;
                config("hostgroups", "POST", "", JSON.object().put("groupId", hg).put("host", v.host).put("port", v.port).put("scheme", v.scheme).put("type", "Active").put("health", ""));
                LOG.info("Docker discovery: {}{} now also goes to {}:{}", s.host, s.path, v.host, v.port);
            }
            for (HostGroup h : current) {
                if (s.servers.stream().anyMatch(v -> v.host.equals(h.getHost()) && v.port.equals(h.getPort()))) continue;
                config("hostgroups", "DELETE", h.getId(), null);
                LOG.info("Docker discovery: {}:{} left {}{}", h.getHost(), h.getPort(), s.host, s.path);
            }
            if (!rt.getTargetSystems().containsKey(tg))
                config("targetsystems", "POST", "", JSON.object().put("name", "docker: " + s.host + s.path).put("groupId", tg).put("hostGroupId", hg).put("scheme", s.servers.get(0).scheme));
            if (mine == null) {
                boolean local = s.host.equals("localhost") || s.host.endsWith(".localhost");
                config("sourcesystems", "POST", "", JSON.object().put("name", "docker: " + s.host + (s.path.equals("/") ? "" : s.path)).put("host", s.host).put("basePath", s.path).put("target", tg)
                        .put("scheme", s.https ? "https" : "http").put("port", System.getProperty(s.https ? "sport" : "port", s.https ? "443" : "80")).put("autoProcure", s.https && !local));
                LOG.info("Docker discovery: new route {}://{}{} for {}", s.https ? "https" : "http", s.host, s.path, s.containers);
            }
            Map<String, Object> r = new LinkedHashMap<>();
            r.put("host", s.host);
            r.put("path", s.path);
            r.put("containers", s.containers);
            r.put("servers", s.servers.stream().map(v -> v.host + ":" + v.port).toList());
            routes.add(r);
        }
        // ours, with no container left
        for (TargetSystem t : List.copyOf(rt.getTargetSystems().values())) {
            String tg = t.getGroupId();
            if (tg == null || !tg.startsWith("dt-") || bySlug.containsKey(tg.substring(3))) continue;
            String slug = tg.substring(3), hg = "dh-" + slug;
            for (HostGroup h : rt.getHostGroups().stream().filter(x -> hg.equals(x.getGroupId())).toList()) config("hostgroups", "DELETE", h.getId(), null);
            long since = goneSince.computeIfAbsent(slug, k -> now);
            if (now - since < removeMs) continue;
            for (SourceSystem x : rt.getSourceSystsems().stream().filter(x -> tg.equals(x.getTarget())).toList()) {
                config("sourcesystems", "DELETE", x.getId(), null);
                LOG.info("Docker discovery: removed route {} (its containers are gone)", x.getName());
            }
            config("targetsystems", "DELETE", t.getId(), null);
            goneSince.remove(slug);
        }
        Map<String, Object> st = new LinkedHashMap<>();
        st.put("enabled", true);
        st.put("checkedAt", now);
        st.put("routes", routes);
        st.put("skipped", skipped);
        status = st;
    }

    // ------------------------------------------------------------------ Docker's API, over its socket

    /** GET against {@code unix:///path} or {@code tcp://host:port}; the body of a 200 answer. */
    static String get(String endpoint, String path) throws Exception {
        boolean unix = endpoint.startsWith("unix://");
        URI tcp = unix ? null : URI.create(endpoint.replaceFirst("^tcp://", "http://"));
        // shortcut: no read timeout; a daemon that accepts and never answers stalls discovery (routes stay as they are) until it is restarted
        try (SocketChannel ch = unix ? SocketChannel.open(StandardProtocolFamily.UNIX) : SocketChannel.open()) {
            ch.connect(unix ? UnixDomainSocketAddress.of(endpoint.substring("unix://".length())) : new InetSocketAddress(tcp.getHost(), tcp.getPort() < 0 ? 2375 : tcp.getPort()));
            ch.write(ByteBuffer.wrap(("GET " + path + " HTTP/1.0\r\nHost: docker\r\nAccept: application/json\r\n\r\n").getBytes(StandardCharsets.UTF_8)));
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            ByteBuffer buf = ByteBuffer.allocate(65536);
            while (ch.read(buf) >= 0) {
                all.write(buf.array(), 0, buf.position());
                buf.clear();
                if (all.size() > 16 * 1024 * 1024) throw new IllegalStateException("Docker's answer is too large");
            }
            String answer = all.toString(StandardCharsets.UTF_8);
            int split = answer.indexOf("\r\n\r\n");
            if (split < 0 || !answer.startsWith("HTTP/")) throw new IllegalStateException("that isn't Docker's API at " + endpoint);
            String head = answer.substring(0, split), body = answer.substring(split + 4);
            if (!head.split("\r\n")[0].contains(" 200")) throw new IllegalStateException("Docker answered " + head.split("\r\n")[0]);
            return head.toLowerCase(Locale.ROOT).contains("transfer-encoding: chunked") ? unchunk(body) : body;
        } catch (java.io.IOException e) {
            throw new IllegalStateException("can't reach Docker at " + endpoint + " (" + e.getMessage() + "). Is the socket mounted and readable?");
        }
    }

    static String unchunk(String body) {
        StringBuilder out = new StringBuilder();
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        int at = 0;
        while (at < b.length) {
            int eol = at;
            while (eol < b.length - 1 && !(b[eol] == '\r' && b[eol + 1] == '\n')) eol++;
            int size = Integer.parseInt(new String(b, at, eol - at, StandardCharsets.US_ASCII).split(";")[0].trim(), 16);
            if (size == 0) break;
            out.append(new String(b, eol + 2, size, StandardCharsets.UTF_8));
            at = eol + 2 + size + 2;
        }
        return out.toString();
    }

    // ------------------------------------------------------------------ GET /docker

    @Override
    public boolean isAuthNeeded() {
        return true;
    }

    @Override
    public RequestRoutingResponse handle(String method, String uri, String body) {
        return RequestRoutingResponse.succes(JSON.toString(enabled() ? status : Map.of("enabled", false)));
    }
}
