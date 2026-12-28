package com.scaleguard.agent;

import jdk.jfr.Configuration;
import jdk.jfr.Recording;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lets ScaleGuard record a Flight Recorder profile of this JVM: {@code GET /profile?seconds=30}. Only started when whoever runs
 * the server gave the agent {@code profile=PORT} and put a secret in {@code SCALEGUARD_PROFILE_SECRET}. A request is signed with
 * the secret and works once. Compiled for Java 11, so nothing but the name of this class may be used elsewhere.
 */
public final class Profiler {

    static final int MAX_SECONDS = 60, MIN_SECRET = 16;
    private static final long MAX_BYTES = 50_000_000, MAX_SKEW_MS = 300_000;
    /** What may hold passwords: they are in every recording otherwise, and say nothing about speed. */
    private static final String[] LEFT_OUT = {"jdk.InitialEnvironmentVariable", "jdk.InitialSystemProperty", "jdk.JVMInformation", "jdk.SystemProcess"};

    private final byte[] secret;
    private long lastTime;

    Profiler(String secret) {
        this.secret = secret.getBytes(StandardCharsets.UTF_8);
    }

    /** Serves until the application ends; to be called on a daemon thread. */
    public static void start(int port) throws IOException {
        String secret = System.getenv("SCALEGUARD_PROFILE_SECRET");
        if (secret == null || secret.length() < MIN_SECRET)
            throw new IllegalArgumentException("SCALEGUARD_PROFILE_SECRET must be set to at least " + MIN_SECRET + " characters");
        Profiler p = new Profiler(secret);
        // plain sockets, as the JVM's own class loader, which has this class, can't see the JDK's HTTP server
        try (ServerSocket server = new ServerSocket(port, 5)) {
            System.err.println("ScaleGuard agent: profiles can be recorded on port " + port);
            while (true) {      // one at a time, so recordings can't pile up
                try (Socket s = server.accept()) {
                    s.setSoTimeout(5000);
                    p.handle(s);
                } catch (IOException e) {       // the caller went away
                }
            }
        }
    }

    private void handle(Socket s) throws IOException {
        String request = head(s.getInputStream());
        Matcher query = Pattern.compile("^GET /profile\\?seconds=(\\d{1,3}) HTTP/1\\.1\r\n").matcher(request);
        int seconds = query.find() ? Integer.parseInt(query.group(1)) : 0;
        if (!allowed(header(request, "X-ScaleGuard-Time"), seconds, header(request, "X-ScaleGuard-Signature"), System.currentTimeMillis())) {
            answer(s, "403 Forbidden", 0);
            return;
        }
        System.err.println("ScaleGuard agent: recording a profile of " + seconds + " seconds for " + s.getInetAddress().getHostAddress());
        Path file = Files.createTempFile("scaleguard", ".jfr");
        try (Recording r = new Recording(Configuration.getConfiguration("profile"))) {
            for (String event : LEFT_OUT) r.disable(event);
            r.setMaxSize(MAX_BYTES);
            r.start();
            Thread.sleep(seconds * 1000L);
            r.stop();
            r.dump(file);
            answer(s, "200 OK", Files.size(file));
            Files.copy(file, s.getOutputStream());
        } catch (IOException e) {
            throw e;
        } catch (Exception | LinkageError e) {
            System.err.println("ScaleGuard agent: no profile: " + e);
            answer(s, "500 Internal Server Error", 0);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** The request up to the empty line; there is no body. */
    private static String head(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        long end = System.nanoTime() + 5_000_000_000L;
        while (b.indexOf("\r\n\r\n") < 0) {
            int c = in.read();
            if (c < 0 || b.length() > 4096 || System.nanoTime() > end) throw new IOException("no request");
            b.append((char) c);
        }
        return b.toString();
    }

    private static String header(String request, String name) {
        Matcher m = Pattern.compile("\r\n" + name + ": *([^\r]*)\r\n", Pattern.CASE_INSENSITIVE).matcher(request);
        return m.find() ? m.group(1).trim() : null;
    }

    private static void answer(Socket s, String status, long length) throws IOException {
        s.getOutputStream().write(("HTTP/1.1 " + status + "\r\nContent-Type: application/octet-stream\r\nContent-Length: " + length
                + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
    }

    /** Signed with the secret, recent, and newer than the last one, so a request someone overheard is of no use. */
    synchronized boolean allowed(String time, int seconds, String signature, long now) {
        if (time == null || signature == null || !time.matches("\\d{1,15}") || seconds < 1 || seconds > MAX_SECONDS) return false;
        long t = Long.parseLong(time);
        if (!MessageDigest.isEqual(sign(time, seconds).getBytes(StandardCharsets.UTF_8), signature.getBytes(StandardCharsets.UTF_8))) return false;
        if (Math.abs(now - t) > MAX_SKEW_MS || t <= lastTime) return false;
        lastTime = t;
        return true;
    }

    String sign(String time, int seconds) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            StringBuilder hex = new StringBuilder();
            for (byte b : mac.doFinal((time + "|" + seconds).getBytes(StandardCharsets.UTF_8))) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (java.security.GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
