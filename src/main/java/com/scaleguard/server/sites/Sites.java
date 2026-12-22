package com.scaleguard.server.sites;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scaleguard.server.cluster.ClusterManager;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * The hosted sites of this gateway: definitions (replicated table {@code sites}, mirrored in memory), the version each one
 * serves, and the worker that turns pushes into deploys. Only the cluster's master deploys; every node serves.
 */
public final class Sites {

    private static final Logger LOG = LoggerFactory.getLogger(Sites.class);
    static final ObjectMapper JSON = new ObjectMapper();
    private static final String GITHUB = "sites.github", S3 = "sites.s3";
    /** Good deploys kept for rollback. */
    static final int KEEP = 10;
    private static final long TICK_MS = 5_000, BUILDING_MS = 10_000, UPLOAD_LOST_MS = 1_800_000, POLL_MS = Math.max(10, Long.getLong("scaleguard.sites.pollSeconds", 60)) * 1000;

    private static final Sites INSTANCE = new Sites();

    public static Sites get() {
        return INSTANCE;
    }

    /** What a site answers with right now. Swapped as a whole when a deploy goes live. */
    record Live(String deployId, Map<String, SiteStore.Entry> files) {}

    final SiteStore store = new SiteStore();
    private volatile Map<String, SiteDef> defs = new LinkedHashMap<>();
    private final Map<String, Live> live = new ConcurrentHashMap<>();
    private volatile GitHubApp github;
    private volatile S3Client.Config s3;
    private final Set<String> busy = ConcurrentHashMap.newKeySet();
    private final Map<String, Long> checked = new ConcurrentHashMap<>();
    private boolean started;

    private Sites() {}

    // ------------------------------------------------------------------ settings and definitions

    GitHubApp github() {
        return github;
    }

    S3Client.Config s3() {
        return s3;
    }

    private S3Client s3For(SiteDef d) {
        S3Client.Config c = s3;
        return d.s3() && c != null ? new S3Client(c) : null;
    }

    SiteDef find(String id) {
        return id == null ? null : defs.get(id);
    }

    List<SiteDef> all() {
        List<SiteDef> l = new ArrayList<>(defs.values());
        l.sort((a, b) -> String.valueOf(a.name).compareToIgnoreCase(String.valueOf(b.name)));
        return l;
    }

    Live live(String id) {
        return live.get(id);
    }

    /** Reads everything again: at startup, and when another node changed something. */
    public synchronized void reload() {
        try {
            Map<String, String> p = new LinkedHashMap<>();
            for (SystemProperty x : SystemPropertyDB.getInstance().readAll()) {
                if (x.getId() != null && x.getId().startsWith("sites.") && x.getValue() != null) p.put(x.getId(), x.getValue());
            }
            s3 = p.get(S3) == null ? null : JSON.readValue(p.get(S3), S3Client.Config.class);
            github = p.get(GITHUB) == null ? null : new GitHubApp(JSON.readValue(p.get(GITHUB), GitHubApp.Config.class));
            Map<String, SiteDef> fresh = new LinkedHashMap<>();
            for (SiteRow r : SiteDB.getInstance().readAll()) {
                try {
                    SiteDef d = JSON.readValue(r.getPayload(), SiteDef.class);
                    d.id = r.getId();
                    fresh.put(d.id, d);
                } catch (Exception e) {
                    LOG.warn("Skipping unreadable site {}: {}", r.getId(), e.toString());
                }
            }
            defs = fresh;
            live.keySet().retainAll(fresh.keySet());
            fresh.values().forEach(this::showLive);
        } catch (Throwable e) {
            LOG.error("Could not reload sites: {}", e.toString());
        }
    }

    /** Starts the worker once. */
    public synchronized void start() {
        reload();
        if (started) return;
        started = true;
        Thread.ofVirtual().name("sg-sites").start(() -> {
            while (true) {
                try {
                    Thread.sleep(TICK_MS);
                    tick();
                } catch (InterruptedException e) {
                    return;
                } catch (Throwable e) {
                    LOG.warn("Sites check failed: {}", e.toString());
                }
            }
        });
    }

    private void tick() {
        List<SiteDef> sites = all();
        for (SiteDef d : sites) showLive(d);         // retries a version S3 couldn't deliver before
        if (!ClusterManager.isLeader()) return;
        for (SiteDef d : sites) {
            // the server stopped while an upload was being published; nothing can continue it
            for (SiteDef.Deploy p : d.deploys) {
                if (d.uploaded() && p.unfinished() && System.currentTimeMillis() - p.at > UPLOAD_LOST_MS) {
                    try {
                        finish(d.id, p.id, "The server stopped before this was published. Upload it again.");
                    } catch (Exception e) {
                        LOG.warn("Site {}: {}", d.name, e.toString());
                    }
                }
            }
        }
        if (github == null) return;
        long now = System.currentTimeMillis(), idle = Math.max(POLL_MS, sites.size() * 1500L);      // GitHub allows about 5000 calls an hour
        for (SiteDef d : sites) {
            if (d.uploaded()) continue;
            boolean building = d.build && d.deploys.isEmpty() || d.deploys.stream().anyMatch(SiteDef.Deploy::unfinished);
            if (now - checked.getOrDefault(d.id, 0L) >= (building ? BUILDING_MS : idle)) check(d.id, false);
        }
    }

    /** Points requests at the site's live deploy as soon as its file list is here; until then the previous one stays. */
    private void showLive(SiteDef d) {
        Live l = live.get(d.id);
        if (d.live == null || (l != null && l.deployId.equals(d.live)) || !busy.add("live:" + d.id)) return;
        Thread.ofVirtual().name("sg-site-live").start(() -> {
            try {
                Map<String, SiteStore.Entry> files = store.manifest(d.id, d.live, s3For(d));
                SiteDef now = find(d.id);
                if (files != null && now != null && d.live.equals(now.live)) live.put(d.id, new Live(d.live, files));
                if (files != null && d.s3() && !ClusterManager.isLeader()) store.prune(d, List.of(), null);     // this node's cache only
            } catch (Exception e) {
                LOG.warn("Site {}: could not load its files: {}", d.name, e.toString());
            } finally {
                busy.remove("live:" + d.id);
            }
        });
    }

    private final Map<String, CompletableFuture<Void>> fetching = new ConcurrentHashMap<>();

    /** Brings one file of an S3 site to this node; requests for the same file wait for the same download. */
    CompletableFuture<Void> fetch(SiteDef d, String path, SiteStore.Entry e) {
        String key = d.id + "/" + e.hash();
        CompletableFuture<Void> mine = new CompletableFuture<>(), other = fetching.putIfAbsent(key, mine);
        if (other != null) return other;
        Thread.ofVirtual().name("sg-site-fetch").start(() -> {
            try {
                S3Client c = s3For(d);
                if (c == null) throw new java.io.FileNotFoundException(path);
                store.fetch(d.id, path, e, c);
                fetching.remove(key);
                mine.complete(null);
            } catch (Throwable x) {
                LOG.warn("Site {}: could not load {}: {}", d.name, path, x.toString());
                fetching.remove(key);
                mine.completeExceptionally(x);
            }
        });
        return mine;
    }

    /** Changes one site and saves it. All writes go through here, so a deploy and an edit never overwrite each other. */
    private synchronized SiteDef change(String id, Consumer<SiteDef> edit) throws Exception {
        SiteDef old = defs.get(id);
        if (old == null) return null;
        SiteDef d = JSON.readValue(JSON.writeValueAsBytes(old), SiteDef.class);
        edit.accept(d);
        write(d);
        return d;
    }

    private synchronized void write(SiteDef d) throws Exception {
        SiteRow r = new SiteRow();
        r.setId(d.id);
        r.setName(d.name);
        r.setPayload(JSON.writeValueAsString(d));
        r.setMts(System.currentTimeMillis());
        r.setUts(r.getMts());
        SiteDB.getInstance().save(r);
        Map<String, SiteDef> m = new LinkedHashMap<>(defs);
        m.put(d.id, d);
        defs = m;
    }

    /** Creates or edits a site and, for a built one, puts its workflow file in the repository. */
    SiteDef save(String id, SiteDef in) throws Exception {
        SiteDef old = find(id);
        if (old != null) {
            in.storage = old.storage;
            in.repo = old.repo;
            if (in.branch == null) in.branch = old.branch;
        }
        String bad = in.validate();
        if (bad == null && in.s3() && s3 == null) bad = "set up S3 first";
        if (bad == null && github == null && !in.uploaded()) bad = "connect GitHub first";
        if (bad != null) throw new IllegalArgumentException(bad);
        in.id = old == null ? UUID.randomUUID().toString() : id;
        // checked before anything is saved: the repository is reachable, the branch exists, the workflow can be written
        if (in.build) writeWorkflow(in);
        else if (!in.uploaded()) github.repo("GET", in.repo, "/commits/" + GitHubApp.enc(in.branch), null);
        if (old != null && old.build && (!in.build || !old.branch.equals(in.branch))) removeWorkflow(old);
        if (old == null) {
            in.live = null;
            in.error = null;
            in.deploys = new ArrayList<>();
            write(in);
        } else {
            boolean source = !Objects.equals(old.branch, in.branch) || old.build != in.build || !old.rootDir.equals(in.rootDir) || !old.outputDir.equals(in.outputDir);
            change(id, d -> {
                d.name = in.name;
                d.branch = in.branch;
                d.rootDir = in.rootDir;
                d.build = in.build;
                d.installCommand = in.installCommand;
                d.buildCommand = in.buildCommand;
                d.outputDir = in.outputDir;
                d.spa = in.spa;
            });
            if (!in.build && source) check(id, true);
        }
        checked.remove(in.id);
        return find(in.id);
    }

    void delete(String id) throws Exception {
        SiteDef d = find(id);
        if (d == null) return;
        if (!busy.add(id)) throw new IllegalArgumentException("a deploy is running; try again when it has finished");
        try {
            synchronized (this) {
                SiteDB.getInstance().delete(id);
                Map<String, SiteDef> m = new LinkedHashMap<>(defs);
                m.remove(id);
                defs = m;
                live.remove(id);
            }
            if (d.build) {
                try {
                    removeWorkflow(d);
                } catch (Exception e) {
                    LOG.warn("Site {}: the workflow file is still in {}: {}", d.name, d.repo, e.getMessage());
                }
            }
            try {
                List<String> deploys = d.deploys.stream().map(x -> x.id).toList();
                d = JSON.readValue(JSON.writeValueAsBytes(d), SiteDef.class);
                d.deploys.clear();
                store.prune(d, deploys, s3For(d));
            } catch (Exception e) {
                LOG.warn("Site {}: some of its files were not deleted: {}", d.name, e.toString());
            }
        } finally {
            busy.remove(id);
        }
    }

    void rollTo(String id, String deployId) throws Exception {
        SiteDef d = find(id);
        if (d.deploys.stream().noneMatch(x -> x.id.equals(deployId) && "ready".equals(x.status))) throw new IllegalArgumentException("that deploy can't be served");
        if (store.manifest(id, deployId, s3For(d)) == null) throw new IllegalArgumentException("the files of that deploy are no longer stored");
        showLive(change(id, x -> x.live = deployId));
    }

    // ------------------------------------------------------------------ GitHub and S3 settings

    private synchronized void setting(String name, Object value) throws Exception {
        SystemProperty p = new SystemProperty();
        p.setId(name);
        p.setName(name);
        p.setGroupname("sites");
        p.setValue(JSON.writeValueAsString(value));
        p.setMts(System.currentTimeMillis());
        p.setUts(p.getMts());
        SystemPropertyDB.getInstance().save(List.of(p));
    }

    void connectGitHub(String code) throws Exception {
        GitHubApp app = new GitHubApp(GitHubApp.exchange(code));
        setting(GITHUB, app.config);
        github = app;
    }

    void disconnectGitHub() throws Exception {
        SystemPropertyDB.getInstance().delete(GITHUB);
        github = null;
    }

    /** Tries the bucket for real before saving, so a wrong key shows up here and not on the first deploy. */
    void saveS3(S3Client.Config c) throws Exception {
        S3Client.Config old = s3;
        if (old != null && (c.secretKey == null || c.secretKey.isBlank()) && Objects.equals(c.accessKey, old.accessKey)) c.secretKey = old.secretKey;
        String bad = c.validate();
        if (bad == null && old != null && !old.sameBucket(c) && all().stream().anyMatch(SiteDef::s3)) bad = "sites keep files in the current bucket; delete them before changing it (new keys are fine)";
        if (bad != null) throw new IllegalArgumentException(bad);
        S3Client t = new S3Client(c);
        String key = "scaleguard-test-" + UUID.randomUUID();
        byte[] data = key.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        t.put(key, data);
        if (!java.util.Arrays.equals(data, t.get(key))) throw new IllegalArgumentException("the bucket returned something else than was stored");
        t.delete(key);
        setting(S3, c);
        s3 = c;
    }

    void deleteS3() throws Exception {
        if (all().stream().anyMatch(SiteDef::s3)) throw new IllegalArgumentException("sites still keep their files in S3");
        SystemPropertyDB.getInstance().delete(S3);
        s3 = null;
    }

    // ------------------------------------------------------------------ the workflow file

    private JsonNode workflowInRepo(SiteDef d) throws Exception {
        try {
            return github.repo("GET", d.repo, "/contents/.github/workflows/" + SiteBuild.workflowFile(d) + "?ref=" + GitHubApp.enc(d.branch), null);
        } catch (GitHubApp.ApiException e) {
            if (e.status == 404) return null;
            throw e;
        }
    }

    private void writeWorkflow(SiteDef d) throws Exception {
        String want = SiteBuild.workflow(d);
        JsonNode there = workflowInRepo(d);
        if (there != null && want.equals(new String(Base64.getMimeDecoder().decode(there.path("content").asText()), java.nio.charset.StandardCharsets.UTF_8))) return;
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("message", there == null ? "Deploy to ScaleGuard on every push" : "Update the ScaleGuard deploy settings");
        b.put("content", Base64.getEncoder().encodeToString(want.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        b.put("branch", d.branch);
        if (there != null) b.put("sha", there.path("sha").asText());
        try {
            github.repo("PUT", d.repo, "/contents/.github/workflows/" + SiteBuild.workflowFile(d), b);
        } catch (GitHubApp.ApiException e) {
            throw new IllegalArgumentException("Couldn't add the workflow file to " + d.repo + " (" + d.branch + "). " + e.getMessage());
        }
    }

    private void removeWorkflow(SiteDef d) throws Exception {
        if (github == null) return;
        JsonNode there = workflowInRepo(d);
        if (there == null) return;
        github.repo("DELETE", d.repo, "/contents/.github/workflows/" + SiteBuild.workflowFile(d),
                Map.of("message", "Remove the ScaleGuard deploy", "sha", there.path("sha").asText(), "branch", d.branch));
    }

    // ------------------------------------------------------------------ deploying

    /** A push or a finished build was announced; the check itself reads the truth from GitHub. */
    void announced(String repo) {
        if (!ClusterManager.isLeader()) return;      // shortcut: on other nodes the master's own check, a minute later at most, finds it
        for (SiteDef d : all()) if (d.repo.equalsIgnoreCase(repo)) check(d.id, false);
    }

    /** Looks for something new to deploy, in the background. One check per site at a time. */
    void check(String id, boolean again) {
        if (!busy.add(id)) return;
        checked.put(id, System.currentTimeMillis());
        Thread.ofVirtual().name("sg-site-deploy").start(() -> {
            try {
                SiteDef d = find(id);
                if (d == null || github == null || d.uploaded()) return;
                if (d.build) checkBuild(d, again);
                else checkFiles(d, again);
                if (find(id) != null && find(id).error != null) change(id, x -> x.error = null);
            } catch (Exception e) {
                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                try {
                    SiteDef d = find(id);
                    if (d != null && !m.equals(d.error)) {
                        LOG.warn("Site {}: {}", d.name, m);
                        change(id, x -> x.error = m);
                    }
                } catch (Exception x) {
                    LOG.warn("Site {}: {}", id, x.toString());
                }
            } finally {
                busy.remove(id);
            }
        });
    }

    private static SiteDef.Deploy deploy(SiteDef d, String id) {
        return d.deploys.stream().filter(x -> x.id.equals(id)).findFirst().orElse(null);
    }

    /** Adds a deploy; whatever was still unfinished has been overtaken by it. */
    private String begin(SiteDef d, String sha, String message, String status, String run, String runUrl) throws Exception {
        SiteDef.Deploy n = new SiteDef.Deploy();
        n.id = UUID.randomUUID().toString();
        n.sha = sha;
        String line = message == null ? "" : message.strip().split("\n", 2)[0];
        n.message = line.length() > 120 ? line.substring(0, 120) : line;
        n.status = status;
        n.at = System.currentTimeMillis();
        n.run = run;
        n.runUrl = runUrl;
        change(d.id, x -> {
            x.deploys.forEach(o -> {
                if (o.unfinished()) o.status = "superseded";
            });
            x.deploys.add(0, n);
        });
        return n.id;
    }

    private void checkFiles(SiteDef d, boolean again) throws Exception {
        JsonNode c = github.repo("GET", d.repo, "/commits/" + GitHubApp.enc(d.branch), null);
        String sha = c.path("sha").asText();
        SiteDef.Deploy last = d.deploys.isEmpty() ? null : d.deploys.get(0);
        if (!again && last != null && sha.equals(last.sha) && !last.unfinished()) return;
        String id = begin(d, sha, c.path("commit").path("message").asText(), "publishing", null, null);
        String folder = d.rootDir.isEmpty() ? d.outputDir : d.outputDir.isEmpty() ? d.rootDir : d.rootDir + "/" + d.outputDir;
        publish(d, id, "/zipball/" + sha, null, true, folder);
    }

    private void checkBuild(SiteDef d, boolean again) throws Exception {
        String wf = "/actions/workflows/" + SiteBuild.workflowFile(d);
        if (again) {
            github.repo("POST", d.repo, wf + "/dispatches", Map.of("ref", d.branch));
            checked.put(d.id, System.currentTimeMillis() - POLL_MS + BUILDING_MS);      // the run shows up in a few seconds
            return;
        }
        JsonNode runs;
        try {
            runs = github.repo("GET", d.repo, wf + "/runs?per_page=1&branch=" + GitHubApp.enc(d.branch), null);
        } catch (GitHubApp.ApiException e) {
            if (e.status == 404) return;        // GitHub hasn't picked up the new workflow file yet
            throw e;
        }
        JsonNode run = runs.path("workflow_runs").path(0);
        if (run.isMissingNode()) return;
        String key = run.path("id").asText() + "-" + run.path("run_attempt").asText();
        SiteDef.Deploy known = d.deploys.stream().filter(x -> key.equals(x.run)).findFirst().orElse(null);
        if (known != null && !known.unfinished()) return;
        String id = known != null ? known.id : begin(d, run.path("head_sha").asText(), run.path("head_commit").path("message").asText(), "building", key, run.path("html_url").asText());
        if (!"completed".equals(run.path("status").asText())) return;
        if (!"success".equals(run.path("conclusion").asText())) {
            finish(d.id, id, "The build " + ("cancelled".equals(run.path("conclusion").asText()) ? "was cancelled" : "failed") + " on GitHub.");
            return;
        }
        JsonNode list = github.repo("GET", d.repo, "/actions/runs/" + run.path("id").asText() + "/artifacts?per_page=100", null).path("artifacts");
        for (JsonNode a : list) {
            if (!SiteBuild.artifact(d).equals(a.path("name").asText())) continue;
            change(d.id, x -> deploy(x, id).status = "publishing");
            publish(d, id, "/actions/artifacts/" + a.path("id").asText() + "/zip", null, false, "");
            return;
        }
        finish(d.id, id, "The build finished but uploaded no files.");
    }

    private void finish(String id, String deployId, String error) throws Exception {
        change(id, x -> {
            SiteDef.Deploy p = deploy(x, deployId);
            p.status = "failed";
            p.error = error;
            p.doneAt = System.currentTimeMillis();
        });
    }

    /** Adds one part of an uploaded zip; with the last one ({@code fileName} set) the zip is checked and published in the background. */
    void upload(String id, String uploadId, long offset, byte[] data, String fileName) throws Exception {
        SiteDef d = find(id);
        if (!d.uploaded()) throw new IllegalArgumentException("this site is deployed from GitHub");
        Path zip = store.append(id, uploadId, offset, data);
        if (fileName == null) return;
        if (!busy.add(id)) {
            Files.deleteIfExists(zip);
            throw new IllegalArgumentException("a deploy is running; try again when it has finished");
        }
        boolean started = false;
        try {
            String folder = SiteStore.webRoot(zip), deploy = begin(d, "", fileName, "publishing", null, null);
            Thread.ofVirtual().name("sg-site-deploy").start(() -> {
                try {
                    publish(d, deploy, null, zip, false, folder);
                } catch (Exception e) {
                    LOG.warn("Site {}: {}", d.name, e.toString());
                } finally {
                    busy.remove(id);
                }
            });
            started = true;
        } finally {
            if (!started) {
                busy.remove(id);
                Files.deleteIfExists(zip);
            }
        }
    }

    /** Downloads (or takes the uploaded zip), stores everything, and only then makes the deploy live. The zip is deleted. */
    private void publish(SiteDef d, String deployId, String link, Path uploaded, boolean topFolder, String folder) throws Exception {
        Path zip = uploaded != null ? uploaded : Files.createTempFile("sg-site", ".zip");
        Map<String, SiteStore.Entry> files;
        S3Client s3 = s3For(d);
        try {
            if (d.s3() && s3 == null) throw new IllegalStateException("S3 is not set up");
            if (uploaded == null) github.download(d.repo, link, zip);
            files = store.publish(find(d.id), deployId, zip, topFolder, folder, s3);
        } catch (Exception e) {
            LOG.warn("Site {}: deploy failed: {}", d.name, e.toString());
            finish(d.id, deployId, e.getMessage() == null ? e.toString() : e.getMessage());
            return;
        } finally {
            Files.deleteIfExists(zip);
        }
        List<String> dropped = new ArrayList<>();
        SiteDef now = change(d.id, x -> {
            SiteDef.Deploy p = deploy(x, deployId);
            p.status = "ready";
            p.error = null;
            p.doneAt = System.currentTimeMillis();
            p.files = files.size();
            p.bytes = files.values().stream().mapToLong(SiteStore.Entry::size).sum();
            x.live = deployId;
            dropped.addAll(trim(x));
        });
        live.put(d.id, new Live(deployId, files));
        LOG.info("Site {}: {} files live from {}", d.name, files.size(), d.uploaded() ? "an upload" : now.deploys.get(0).sha);
        try {
            store.prune(now, dropped, s3);
        } catch (Exception e) {
            LOG.warn("Site {}: old files were not cleaned up: {}", d.name, e.toString());
        }
    }

    /** Keeps the newest {@link #KEEP} good deploys and the live one, and as many failed ones. Returns the good ones dropped. */
    static List<String> trim(SiteDef d) {
        List<String> dropped = new ArrayList<>();
        int[] seen = new int[2];
        Set<SiteDef.Deploy> out = new HashSet<>();
        for (SiteDef.Deploy p : d.deploys) {
            boolean good = "ready".equals(p.status);
            if (p.unfinished() || p.id.equals(d.live)) continue;
            if (++seen[good ? 0 : 1] < KEEP) continue;
            out.add(p);
            if (good) dropped.add(p.id);
        }
        d.deploys.removeAll(out);
        return dropped;
    }
}
