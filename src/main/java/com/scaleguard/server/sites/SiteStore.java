package com.scaleguard.server.sites;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.licencing.licensing.LicenceUtil;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Files of the hosted sites. Each distinct content is one file named by its SHA-256, and each deploy is a manifest
 * (path → hash), so a deploy stores only what changed and a rollback moves no files. With S3 storage the same layout is
 * kept in the bucket and the local folder is a cache that refills itself.
 */
final class SiteStore {

    /** One published file. */
    record Entry(String hash, long size) {}

    static final long MAX_BYTES = Long.getLong("scaleguard.sites.maxMb", 1024) * 1024 * 1024;
    static final int MAX_FILES = Integer.getInteger("scaleguard.sites.maxFiles", 50_000);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> TEXT = Set.of("html", "htm", "css", "js", "mjs", "json", "map", "svg", "txt", "xml", "webmanifest", "md", "csv", "wasm");

    private final Path root;

    SiteStore() {
        this(Path.of(System.getProperty("scaleguard.sites.path", LicenceUtil.dataDir() + "/sites")));
    }

    SiteStore(Path root) {
        this.root = root;
    }

    private Path dir(String siteId) throws IOException {
        return Files.createDirectories(inside(root.resolve(siteId)));
    }

    Path file(String siteId, String hash) {
        return inside(root.resolve(siteId).resolve(hash));
    }

    /** The path itself, refused when an id would lead out of the sites folder. */
    private Path inside(Path p) {
        if (!p.normalize().startsWith(root.normalize())) throw new IllegalArgumentException("not a site file");
        return p;
    }

    static String extension(String path) {
        int dot = path.lastIndexOf('.');
        return dot <= path.lastIndexOf('/') ? "" : path.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
    }

    static boolean compressible(String path, long size) {
        return size >= 1024 && TEXT.contains(extension(path));
    }

    /**
     * Stores the files of a downloaded zip as a deploy. {@code topFolder}: the zip wraps everything in one folder (a GitHub
     * source download); {@code folder}: publish only what is under it. Nothing is live until the caller says so.
     */
    Map<String, Entry> publish(SiteDef site, String deployId, Path zip, boolean topFolder, String folder, S3Client s3) throws Exception {
        Path dir = dir(site.id);
        String prefix = folder.isEmpty() ? "" : folder + "/";
        Map<String, Entry> files = new HashMap<>();
        long total = 0;
        try (ZipFile z = new ZipFile(zip.toFile())) {
            for (Enumeration<? extends ZipEntry> en = z.entries(); en.hasMoreElements(); ) {
                ZipEntry e = en.nextElement();
                String path = e.getName().replace('\\', '/');
                if (topFolder) path = path.substring(path.indexOf('/') + 1);
                if (e.isDirectory() || !path.startsWith(prefix)) continue;
                path = path.substring(prefix.length());
                // dotfiles (.env, .github, .git) are never published; that also rules out ".." parts
                if (path.isEmpty() || path.startsWith(".") || path.contains("/.") || path.startsWith("/")) continue;
                if (files.size() >= MAX_FILES) throw new IOException("more than " + MAX_FILES + " files");
                Entry stored;
                try (InputStream in = z.getInputStream(e)) {
                    stored = store(dir, in, path, MAX_BYTES - total);
                }
                total += stored.size;
                files.put(path, stored);
            }
        }
        if (files.isEmpty()) throw new IOException(folder.isEmpty() ? "no files to publish" : "no files in the folder " + folder);
        byte[] manifest = write(files);
        if (s3 != null) {
            Set<String> have = referenced(site, s3);
            Map<String, Entry> upload = new HashMap<>();
            for (Entry f : files.values()) if (!have.contains(f.hash)) upload.put(f.hash, f);
            inParallel(upload.keySet(), h -> s3.put(site.id + "/" + h, file(site.id, h), h));
            // shortcut: files uploaded by a deploy that fails half-way stay in the bucket; clean them by listing it if that ever adds up
            s3.put(site.id + "/" + deployId + ".json", manifest);
        }
        writeFile(dir.resolve(deployId + ".json"), manifest);
        return files;
    }

    /**
     * The folder of an uploaded zip that holds the site: the top, or the folder(s) everything is wrapped in ("dist/index.html").
     * @throws IllegalArgumentException when it isn't a zip or has no index.html there
     */
    static String webRoot(Path zip) throws IOException {
        List<String> names;
        try (ZipFile z = new ZipFile(zip.toFile())) {
            names = z.stream().filter(e -> !e.isDirectory()).map(e -> e.getName().replace('\\', '/'))
                    .filter(n -> !n.startsWith(".") && !n.contains("/.") && !n.startsWith("__MACOSX/")).toList();
        } catch (java.util.zip.ZipException e) {
            throw new IllegalArgumentException("that file isn't a zip that can be read");
        }
        String at = "";
        while (!names.contains(at + "index.html")) {
            int from = at.length();
            Set<String> tops = new HashSet<>();
            for (String n : names) tops.add(n.substring(from, Math.max(from, n.indexOf('/', from) + 1)));      // "" for a file
            if (tops.size() != 1 || tops.contains("")) throw new IllegalArgumentException("the zip has no index.html at its top. Zip the finished site (often the dist, build or out folder)");
            at += tops.iterator().next();
        }
        return at.isEmpty() ? "" : at.substring(0, at.length() - 1);
    }

    /** Adds one part of a zip being uploaded. Uploads that stop half-way are removed by {@link #prune} an hour later. */
    Path append(String siteId, String uploadId, long offset, byte[] data) throws IOException {
        if (!uploadId.matches("[0-9a-f]{32}") || data == null) throw new IllegalArgumentException("uploadId (32 hex digits) and data are required");
        Path part = dir(siteId).resolve("upload-" + uploadId + ".tmp");
        long have = Files.exists(part) ? Files.size(part) : 0;
        if (offset != have) throw new IllegalArgumentException("the upload was interrupted; start it again");
        if (have + data.length > MAX_BYTES) {
            Files.deleteIfExists(part);
            throw new IllegalArgumentException("the zip is larger than " + MAX_BYTES / 1024 / 1024 + " MB");
        }
        return Files.write(part, data, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND);
    }

    /** Copies a stream to a file named by its content, unless it is there already, with a gzip copy for text. */
    private static Entry store(Path dir, InputStream in, String path, long limit) throws Exception {
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        Path tmp = Files.createTempFile(dir, "in", ".tmp");
        try {
            long size = 0;
            try (OutputStream out = Files.newOutputStream(tmp)) {
                InputStream d = new DigestInputStream(in, sha);
                byte[] buf = new byte[65536];
                for (int n; (n = d.read(buf)) > 0; ) {
                    if ((size += n) > limit) throw new IOException("the site is larger than " + MAX_BYTES / 1024 / 1024 + " MB");
                    out.write(buf, 0, n);
                }
            }
            String hash = HexFormat.of().formatHex(sha.digest());
            Path to = dir.resolve(hash);
            if (compressible(path, size) && !Files.exists(dir.resolve(hash + ".gz"))) {
                Path gz = Files.createTempFile(dir, "gz", ".tmp");
                try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(gz), 65536)) {
                    Files.copy(tmp, out);
                }
                Files.move(gz, dir.resolve(hash + ".gz"), StandardCopyOption.ATOMIC_MOVE);
            }
            if (!Files.exists(to)) Files.move(tmp, to, StandardCopyOption.ATOMIC_MOVE);
            return new Entry(hash, size);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** Brings one file from S3 to this node and checks that it is what the manifest says. */
    void fetch(String siteId, String path, Entry want, S3Client s3) throws Exception {
        Path dir = dir(siteId), tmp = Files.createTempFile(dir, "s3", ".tmp");
        try {
            s3.get(siteId + "/" + want.hash, tmp);
            if (Files.size(tmp) != want.size) throw new IOException("incomplete file from S3: " + path);
            try (InputStream in = Files.newInputStream(tmp)) {
                Entry got = store(dir, in, path, Long.MAX_VALUE);
                if (!got.hash.equals(want.hash)) {
                    throw new IOException("the file in S3 was changed: " + path);
                }
            }
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    /** A deploy's files, or null when neither this node nor S3 has them. */
    Map<String, Entry> manifest(String siteId, String deployId, S3Client s3) throws IOException, InterruptedException {
        Path local = inside(root.resolve(siteId).resolve(deployId + ".json"));
        byte[] b;
        try {
            b = Files.readAllBytes(local);
        } catch (NoSuchFileException e) {
            b = s3 == null ? null : s3.get(siteId + "/" + deployId + ".json");
            if (b == null) return null;
            dir(siteId);
            writeFile(local, b);
        }
        Map<String, Entry> m = new HashMap<>();
        JSON.readTree(b).fields().forEachRemaining(f -> m.put(f.getKey(), new Entry(f.getValue().get(0).asText(), f.getValue().get(1).asLong())));
        return m;
    }

    private static byte[] write(Map<String, Entry> files) throws IOException {
        ObjectNode o = JSON.createObjectNode();
        files.forEach((p, e) -> o.putArray(p).add(e.hash).add(e.size));
        return JSON.writeValueAsBytes(o);
    }

    private static void writeFile(Path to, byte[] data) throws IOException {
        Path tmp = Files.createTempFile(to.getParent(), "m", ".tmp");
        Files.write(tmp, data);
        Files.move(tmp, to, StandardCopyOption.ATOMIC_MOVE);
    }

    /** Hashes used by the site's good deploys. Fails rather than guess, so nothing in use is ever deleted. */
    private Set<String> referenced(SiteDef site, S3Client s3) throws IOException, InterruptedException {
        Set<String> used = new HashSet<>();
        for (SiteDef.Deploy d : site.deploys) {
            if (!"ready".equals(d.status)) continue;
            Map<String, Entry> m = manifest(site.id, d.id, s3);
            if (m != null) m.values().forEach(e -> used.add(e.hash));
        }
        return used;
    }

    /** Deletes local files no kept deploy uses, and (with {@code s3}) what the dropped deploys leave in the bucket. */
    void prune(SiteDef site, List<String> droppedDeploys, S3Client s3) throws Exception {
        Set<String> used = referenced(site, s3);
        if (s3 != null) {
            Set<String> gone = new HashSet<>();
            for (String d : droppedDeploys) {
                Map<String, Entry> m = manifest(site.id, d, s3);
                if (m != null) m.values().forEach(e -> { if (!used.contains(e.hash)) gone.add(e.hash); });
            }
            inParallel(gone, h -> s3.delete(site.id + "/" + h));
            for (String d : droppedDeploys) s3.delete(site.id + "/" + d + ".json");
        }
        Set<String> keep = new HashSet<>();
        used.forEach(h -> { keep.add(h); keep.add(h + ".gz"); });
        for (SiteDef.Deploy d : site.deploys) keep.add(d.id + ".json");
        try (var list = Files.list(dir(site.id))) {
            long old = System.currentTimeMillis() - 3_600_000;
            for (Path p : list.toList()) {
                String n = p.getFileName().toString();
                if (n.endsWith(".tmp") && Files.exists(p) && Files.getLastModifiedTime(p).toMillis() > old) continue;     // being written right now
                if (!keep.contains(n)) Files.deleteIfExists(p);
            }
        }
        if (site.deploys.isEmpty()) {
            try {
                Files.deleteIfExists(root.resolve(site.id));
            } catch (java.nio.file.DirectoryNotEmptyException ignored) {
                // a file is still being written
            }
        }
    }

    private interface Work {
        void run(String hash) throws Exception;
    }

    private static void inParallel(Set<String> hashes, Work w) throws Exception {
        Semaphore slots = new Semaphore(16);
        List<Future<?>> all = new ArrayList<>();
        try (ExecutorService ex = Executors.newVirtualThreadPerTaskExecutor()) {
            for (String h : hashes) {
                all.add(ex.submit(() -> {
                    slots.acquire();
                    try {
                        w.run(h);
                    } finally {
                        slots.release();
                    }
                    return null;
                }));
            }
        }
        for (Future<?> f : all) {
            try {
                f.get();
            } catch (java.util.concurrent.ExecutionException e) {
                throw e.getCause() instanceof Exception x ? x : e;
            }
        }
    }
}
