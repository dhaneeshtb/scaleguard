package com.scaleguard.server.s3proxy;

import com.scaleguard.server.ssh.SshServerWithTunnelListener;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;

import java.io.ByteArrayInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A folder on an existing SFTP server (also the way to reach a server people use with scp: it is the same SSH login).
 * The server must show the host key that was saved with the connection, or nothing is sent to it.
 */
final class SftpStore implements Store {

    /** Where to connect and as whom. */
    record Target(String id, String host, int port, String user, String password, String privateKey, String hostKey) {}

    private record Link(SshClient client, AtomicReference<ClientSession> session) {}

    /** One SSH client per saved connection (and its settings), each with its own pinned host key. */
    private static final Map<Target, Link> LINKS = new ConcurrentHashMap<>();
    private static final Duration WAIT = Duration.ofSeconds(15);

    private final Target t;
    private final String base;

    SftpStore(Target t, String folder) {
        this.t = t;
        this.base = folder.isEmpty() ? "" : folder + "/";
    }

    static List<KeyPair> keys(String pem) {
        try {
            List<KeyPair> out = new ArrayList<>();
            Iterable<KeyPair> found = SecurityUtils.loadKeyPairIdentities(null, NamedResource.ofName("key"), new ByteArrayInputStream(pem.getBytes(StandardCharsets.UTF_8)), null);
            if (found != null) found.forEach(out::add);
            if (out.isEmpty()) throw new IllegalArgumentException();
            return out;
        } catch (Exception e) {
            throw new IllegalArgumentException("that is not a private key this server can read (use an unencrypted ECDSA or RSA key)");
        }
    }

    /** The host key a server shows now (SHA256:…), read without signing in. */
    static String hostKey(String host, int port) throws IOException {
        SshServerWithTunnelListener.useJdkCrypto();
        AtomicReference<String> seen = new AtomicReference<>();
        SshClient c = SshClient.setUpDefaultClient();
        c.setServerKeyVerifier((session, address, key) -> {
            seen.set(KeyUtils.getFingerPrint(key));
            return false;       // only looking
        });
        c.start();
        try (ClientSession s = c.connect("scaleguard", host, port).verify(WAIT).getSession()) {
            s.auth().verify(WAIT);
        } catch (IOException | RuntimeException e) {
            if (seen.get() == null) throw new IOException("the SFTP server could not be reached: " + e.getMessage());
        } finally {
            c.stop();
        }
        return seen.get();
    }

    private ClientSession session() throws IOException {
        Link l = LINKS.computeIfAbsent(t, x -> {
            // settings of this connection that are no longer saved leave their client behind: close it
            LINKS.entrySet().removeIf(e -> {
                if (!e.getKey().id().equals(t.id())) return false;
                e.getValue().client().stop();
                return true;
            });
            SshServerWithTunnelListener.useJdkCrypto();
            SshClient c = SshClient.setUpDefaultClient();
            c.setServerKeyVerifier((session, address, key) -> t.hostKey() != null && t.hostKey().equals(KeyUtils.getFingerPrint(key)));
            c.start();
            return new Link(c, new AtomicReference<>());
        });
        synchronized (l) {
            ClientSession s = l.session().get();
            if (s != null && s.isOpen() && s.isAuthenticated()) return s;
            try {
                s = l.client().connect(t.user(), t.host(), t.port()).verify(WAIT).getSession();
                if (t.privateKey() != null && !t.privateKey().isBlank()) keys(t.privateKey()).forEach(s::addPublicKeyIdentity);
                if (t.password() != null && !t.password().isEmpty()) s.addPasswordIdentity(t.password());
                s.auth().verify(WAIT);
            } catch (IOException | RuntimeException e) {
                throw new IOException("the SFTP server refused the connection (check the login, and that its host key is still the saved one)");
            }
            l.session().set(s);
            return s;
        }
    }

    private SftpClient open() throws IOException {
        return SftpClientFactory.instance().createSftpClient(session());
    }

    private String real(String path) throws IOException {
        Store.plainName(path);
        String p = base + path;
        return p.isEmpty() ? "." : p;
    }

    private static boolean missing(IOException e) {
        return e instanceof SftpException s && (s.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE || s.getStatus() == SftpConstants.SSH_FX_NO_SUCH_PATH);
    }

    @Override
    public List<Item> list(String dir) throws IOException {
        List<Item> out = new ArrayList<>();
        try (SftpClient s = open()) {
            for (SftpClient.DirEntry e : s.readDir(real(dir))) {
                String name = e.getFilename();
                if (name.equals(".") || name.equals("..")) continue;
                SftpClient.Attributes a = e.getAttributes();
                out.add(new Item(name, a.isDirectory(), a.getSize(), a.getModifyTime() == null ? 0 : a.getModifyTime().toMillis()));
                if (out.size() >= ShareFiles.MAX_LIST) break;
            }
        } catch (java.io.UncheckedIOException e) {       // the listing is read while it is walked
            if (missing(e.getCause())) throw new java.nio.file.NoSuchFileException(dir);
            throw e.getCause();
        } catch (IOException e) {
            if (missing(e)) throw new java.nio.file.NoSuchFileException(dir);
            throw e;
        }
        return out;
    }

    @Override
    public Item stat(String path) throws IOException {
        try (SftpClient s = open()) {
            SftpClient.Attributes a = s.stat(real(path));
            return new Item(path.substring(path.lastIndexOf('/') + 1), a.isDirectory(), a.getSize(), a.getModifyTime() == null ? 0 : a.getModifyTime().toMillis());
        } catch (IOException e) {
            if (missing(e)) return null;
            throw e;
        }
    }

    @Override
    public InputStream read(String path, long from) throws IOException {
        SftpClient s = open();
        try {
            InputStream in = s.read(real(path));
            if (from > 0) in.skipNBytes(from);
            return new FilterInputStream(in) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                    } finally {
                        s.close();
                    }
                }
            };
        } catch (IOException | RuntimeException e) {
            s.close();
            if (e instanceof IOException io && missing(io)) throw new java.nio.file.NoSuchFileException(path);
            throw e;
        }
    }

    @Override
    public void write(String path, Path file) throws IOException {
        try (SftpClient s = open(); OutputStream out = s.write(real(path))) {
            Files.copy(file, out);
        }
    }

    @Override
    public void write(String path, byte[] data) throws IOException {
        try (SftpClient s = open(); OutputStream out = s.write(real(path))) {
            out.write(data);
        }
    }

    @Override
    public void delete(String path) throws IOException {
        try (SftpClient s = open()) {
            s.remove(real(path));
        }
    }

    @Override
    public void rmdir(String path) throws IOException {
        try (SftpClient s = open()) {
            String real = real(path);
            for (SftpClient.DirEntry e : s.readDir(real)) if (!e.getFilename().equals(".") && !e.getFilename().equals("..")) throw new DirectoryNotEmptyException(path);
            s.rmdir(real);
        } catch (java.io.UncheckedIOException e) {
            throw e.getCause();
        }
    }

    @Override
    public void mkdir(String path) throws IOException {
        try (SftpClient s = open()) {
            s.mkdir(real(path));
        }
    }

    @Override
    public void rename(String from, String to) throws IOException {
        try (SftpClient s = open()) {
            s.rename(real(from), real(to));
        }
    }
}
