package com.scaleguard.server.s3proxy;

import com.scaleguard.server.sites.S3Client;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.TreeMap;

/**
 * The files of one share, wherever they really are: an S3 bucket, an SFTP server or an FTP server. Paths are relative to
 * the share's folder, without a slash in front ("" is the folder itself) and already checked for "." and ".." by the caller.
 */
interface Store {

    record Item(String name, boolean dir, long size, long modified) {}

    /** What is directly in a folder. */
    List<Item> list(String dir) throws IOException;

    /** Null when there is nothing by that name. */
    Item stat(String path) throws IOException;

    /** The file's bytes from {@code from} on. The caller closes the stream. */
    InputStream read(String path, long from) throws IOException;

    /** Stores a file as a whole, replacing one of the same name. */
    void write(String path, Path file) throws IOException;

    void delete(String path) throws IOException;

    /** Removes an empty folder; DirectoryNotEmptyException when it isn't. */
    void rmdir(String path) throws IOException;

    void mkdir(String path) throws IOException;

    /** Renames one file. */
    void rename(String from, String to) throws IOException;

    /** The same for a small file already in memory: no temporary file. */
    void write(String path, byte[] data) throws IOException;

    /** Names a real file system would treat specially are refused before they reach an SFTP or FTP server. */
    static void plainName(String path) {
        for (int i = 0; i < path.length(); i++) {
            char ch = path.charAt(i);
            if (ch < 0x20 || ch == 0x7f || ch == '\\') throw new IllegalArgumentException("The name contains a character that is not allowed.");
        }
    }

    /** An S3 bucket: folders are name prefixes, and an empty one exists as an object named "folder/". */
    final class S3 implements Store {
        private final S3Client.Config c;
        private final String base;

        S3(S3Client.Config c) {
            this.c = c;
            this.base = c.prefix.isEmpty() ? "" : c.prefix + "/";
        }

        private HttpResponse<InputStream> call(String method, String key, List<String[]> query, TreeMap<String, String> headers, byte[] body) throws IOException {
            try {
                return S3ProxyHandler.send(c, method, key, query, headers, body);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            }
        }

        private static int status(HttpResponse<InputStream> r) throws IOException {
            try (InputStream s = r.body()) {
                s.readNBytes(65536);
            }
            return r.statusCode();
        }

        private static void ok(int status) throws IOException {
            if (status / 100 != 2) throw new IOException("the storage refused the request (" + status + ")");
        }

        private ShareFiles.Page page(String prefix, String delimiter, String token, int max) throws IOException {
            List<String[]> q = new ArrayList<>(List.of(new String[]{"list-type", "2"}, new String[]{"prefix", prefix}, new String[]{"max-keys", String.valueOf(max)}));
            if (delimiter != null) q.add(new String[]{"delimiter", delimiter});
            if (token != null) q.add(new String[]{"continuation-token", token});
            HttpResponse<InputStream> r = call("GET", "", q, new TreeMap<>(), null);
            try (InputStream s = r.body()) {
                ok(r.statusCode());
                return ShareFiles.parseList(s.readAllBytes());
            }
        }

        @Override
        public List<Item> list(String dir) throws IOException {
            String prefix = base + (dir.isEmpty() ? "" : dir + "/"), token = null;
            List<Item> out = new ArrayList<>();
            do {
                ShareFiles.Page p = page(prefix, "/", token, 1000);
                for (ShareFiles.Entry e : p.files()) {
                    String name = e.key().substring(Math.min(prefix.length(), e.key().length()));
                    if (!name.isEmpty() && !name.contains("/")) out.add(new Item(name, false, e.size(), e.modified()));      // not the folder's own marker
                }
                for (String f : p.folders()) {
                    String name = f.substring(Math.min(prefix.length(), f.length())).replaceAll("/+$", "");
                    if (!name.isEmpty() && !name.equals(".") && !name.equals("..")) out.add(new Item(name, true, 0, 0));
                }
                token = p.next();
            } while (token != null && out.size() < ShareFiles.MAX_LIST);
            return out;
        }

        @Override
        public Item stat(String path) throws IOException {
            if (path.isEmpty()) return new Item("", true, 0, 0);
            String name = path.substring(path.lastIndexOf('/') + 1);
            HttpResponse<InputStream> r = call("HEAD", base + path, List.of(), new TreeMap<>(), null);
            int status = status(r);
            if (status == 200) {
                long modified = r.headers().firstValue("last-modified").map(v -> ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()).orElse(0L);
                return new Item(name, false, r.headers().firstValueAsLong("content-length").orElse(0), modified);
            }
            if (status != 404) ok(status);
            ShareFiles.Page p = page(base + path + "/", null, null, 1);
            return p.files().isEmpty() && p.folders().isEmpty() ? null : new Item(name, true, 0, 0);
        }

        @Override
        public InputStream read(String path, long from) throws IOException {
            TreeMap<String, String> h = new TreeMap<>();
            if (from > 0) h.put("range", "bytes=" + from + "-");
            HttpResponse<InputStream> r = call("GET", base + path, List.of(), h, null);
            if (r.statusCode() != 200 && r.statusCode() != 206) {
                int status = status(r);
                if (status == 404) throw new java.nio.file.NoSuchFileException(path);
                if (status == 416) return InputStream.nullInputStream();       // from the end on: nothing
                ok(status);
            }
            InputStream in = r.body();
            if (r.statusCode() == 200 && from > 0) in.skipNBytes(from);       // a store that ignores the range sends everything
            return in;
        }

        @Override
        public void write(String path, Path file) throws IOException {
            try {
                MessageDigest md = MessageDigest.getInstance("SHA-256");
                try (InputStream s = Files.newInputStream(file)) {
                    byte[] buf = new byte[1 << 16];
                    for (int n; (n = s.read(buf)) > 0; ) md.update(buf, 0, n);
                }
                ok(status(S3ProxyHandler.send(c, "PUT", base + path, List.of(), new TreeMap<>(), HttpRequest.BodyPublishers.ofFile(file), HexFormat.of().formatHex(md.digest()), Duration.ofHours(1))));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("interrupted");
            } catch (java.security.GeneralSecurityException e) {
                throw new IOException(e);
            }
        }

        @Override
        public void write(String path, byte[] data) throws IOException {
            ok(status(call("PUT", base + path, List.of(), new TreeMap<>(), data)));
        }

        @Override
        public void delete(String path) throws IOException {
            ok(status(call("DELETE", base + path, List.of(), new TreeMap<>(), null)));
        }

        @Override
        public void rmdir(String path) throws IOException {
            String marker = base + path + "/";
            ShareFiles.Page p = page(marker, null, null, 2);
            if (!p.folders().isEmpty() || p.files().stream().anyMatch(e -> !e.key().equals(marker))) throw new DirectoryNotEmptyException(path);
            ok(status(call("DELETE", marker, List.of(), new TreeMap<>(), null)));
        }

        @Override
        public void mkdir(String path) throws IOException {
            ok(status(call("PUT", base + path + "/", List.of(), new TreeMap<>(), new byte[0])));
        }

        /** The bucket copies the object, then the old name is deleted. */
        @Override
        public void rename(String from, String to) throws IOException {
            TreeMap<String, String> h = new TreeMap<>();
            h.put("x-amz-copy-source", "/" + c.bucket + "/" + SigV4.encode(base + from, true));
            HttpResponse<InputStream> r = call("PUT", base + to, List.of(), h, null);
            String answer;
            try (InputStream s = r.body()) {
                answer = new String(s.readNBytes(65536), java.nio.charset.StandardCharsets.UTF_8);
            }
            // a copy can fail after the bucket has already answered 200
            if (r.statusCode() != 200 || answer.contains("<Error>")) throw new IOException("the storage could not copy the file");
            delete(from);
        }
    }
}
