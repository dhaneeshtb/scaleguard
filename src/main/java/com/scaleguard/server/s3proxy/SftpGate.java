package com.scaleguard.server.s3proxy;

import com.scaleguard.server.application.ClientInfo;
import com.scaleguard.server.licencing.licensing.LicenceUtil;
import com.scaleguard.server.ssh.SshServerWithTunnelListener;
import org.apache.sshd.common.NamedFactory;
import org.apache.sshd.common.cipher.BuiltinCiphers;
import org.apache.sshd.common.config.keys.AuthorizedKeyEntry;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntryResolver;
import org.apache.sshd.common.file.FileSystemFactory;
import org.apache.sshd.common.kex.BuiltinDHFactories;
import org.apache.sshd.common.mac.BuiltinMacs;
import org.apache.sshd.common.session.SessionContext;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.scp.server.ScpCommandFactory;
import org.apache.sshd.server.ServerBuilder;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.forward.RejectAllForwardingFilter;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.server.session.ServerSession;
import org.apache.sshd.sftp.server.FileHandle;
import org.apache.sshd.sftp.server.DirectoryHandle;
import org.apache.sshd.sftp.server.SftpFileSystemAccessor;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;
import org.apache.sshd.sftp.server.SftpSubsystemProxy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.channels.SeekableByteChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.attribute.FileAttribute;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SFTP and SCP for data sharing (docs/S3_PROXY.md): an SSH listener that offers file transfer over the shares and
 * nothing else. No shell, no commands but scp, no port forwarding. A partner signs in with the access key id and its
 * secret, with an SSH key registered for it, or with a ScaleGuard OAuth client's id and secret; in each case only when
 * SFTP is switched on for that partner.
 */
public final class SftpGate {

    private static final Logger LOG = LoggerFactory.getLogger(SftpGate.class);
    /** Wrong passwords from one address before it is refused for a while. */
    static final int MAX_FAILURES = 5;
    static final long LOCK_MS = 15 * 60_000;
    private static final Map<String, long[]> FAILURES = new ConcurrentHashMap<>();     // address → {failures, first failure, locked until}
    private static final String NO_SECRET = "no such key: compared so an unknown name takes as long as a wrong secret";

    private static SshServer server;
    private static int port;
    private static volatile String fingerprint;

    private SftpGate() {}

    public static int port() {
        return port;
    }

    /** What partners should see when they connect the first time, e.g. SHA256:…; null while the listener is off. */
    public static String fingerprint() {
        return fingerprint;
    }

    /** Starts, moves or stops the listener so it matches the saved port. Never throws: a busy port must not stop the server. */
    static synchronized void sync(int wanted) {
        if (wanted == port) return;
        try {
            if (server != null) server.stop(true);
        } catch (Exception e) {
            LOG.warn("SFTP listener did not stop cleanly: {}", e.toString());
        }
        server = null;
        port = 0;
        fingerprint = null;
        if (wanted <= 0) return;
        try {
            SshServer s = build(wanted);
            s.start();
            server = s;
            port = wanted;
            fingerprint = KeyUtils.getFingerPrint(s.getKeyPairProvider().loadKeys(null).iterator().next().getPublic());
            LOG.info("SFTP and SCP for data sharing on port {} (host key {})", wanted, fingerprint);
        } catch (Throwable e) {
            LOG.error("SFTP listener could not start on port {}: {}", wanted, e.toString());
        }
    }

    private static SshServer build(int port) {
        SshServerWithTunnelListener.useJdkCrypto();        // before any sshd class reads its security settings
        SshServer s = SshServer.setUpDefaultServer();
        s.setPort(port);
        // shortcut: one host key per server, kept in its data folder; in a cluster behind one name, copy sftp-hostkey.ser to every node
        SimpleGeneratorHostKeyProvider hostKey = new SimpleGeneratorHostKeyProvider(LicenceUtil.homeFile("sftp-hostkey.ser").toPath());
        hostKey.setAlgorithm(KeyUtils.EC_ALGORITHM);
        hostKey.setKeySize(256);
        s.setKeyPairProvider(hostKey);

        // only current algorithms: no CBC, no SHA-1, no small Diffie-Hellman groups
        s.setCipherFactories(new ArrayList<>(NamedFactory.setUpBuiltinFactories(true, List.of(BuiltinCiphers.cc20p1305_openssh, BuiltinCiphers.aes256gcm,
                BuiltinCiphers.aes128gcm, BuiltinCiphers.aes256ctr, BuiltinCiphers.aes128ctr))));
        s.setMacFactories(new ArrayList<>(NamedFactory.setUpBuiltinFactories(true, List.of(BuiltinMacs.hmacsha256etm, BuiltinMacs.hmacsha512etm,
                BuiltinMacs.hmacsha256, BuiltinMacs.hmacsha512))));
        s.setKeyExchangeFactories(NamedFactory.setUpTransformedFactories(true, List.of(BuiltinDHFactories.mlkem768x25519, BuiltinDHFactories.sntrup761x25519_openssh,
                BuiltinDHFactories.curve25519, BuiltinDHFactories.curve25519_libssh, BuiltinDHFactories.ecdhp256, BuiltinDHFactories.ecdhp384, BuiltinDHFactories.ecdhp521,
                BuiltinDHFactories.dhg16_512, BuiltinDHFactories.dhgex256), ServerBuilder.DH2KEX));

        CoreModuleProperties.MAX_AUTH_REQUESTS.set(s, 3);
        CoreModuleProperties.AUTH_TIMEOUT.set(s, Duration.ofSeconds(30));
        CoreModuleProperties.IDLE_TIMEOUT.set(s, Duration.ofMinutes(10));
        CoreModuleProperties.MAX_CONCURRENT_SESSIONS.set(s, 10);
        CoreModuleProperties.SERVER_IDENTIFICATION.set(s, "ScaleGuard");       // not the library's name and version

        s.setPasswordAuthenticator(SftpGate::password);
        s.setPublickeyAuthenticator(SftpGate::publicKey);
        s.setForwardingFilter(RejectAllForwardingFilter.INSTANCE);
        s.setCommandFactory(new ScpCommandFactory.Builder().withFileOpener(SCP_FILES).build());           // scp and nothing else: there is no delegate for other commands
        s.setSubsystemFactories(List.of(new SftpSubsystemFactory.Builder().withFileSystemAccessor(ACCESSOR).withSftpErrorStatusDataHandler(ERRORS).build()));
        s.setFileSystemFactory(new FileSystemFactory() {
            @Override
            public Path getUserHomeDir(SessionContext session) {
                return null;
            }

            @Override
            public FileSystem createFileSystem(SessionContext session) throws IOException {
                S3ProxyStore.Key k = partner(session.getUsername());
                if (k == null) throw new IOException("no access");
                return new ShareFiles.Fs(k.id, ip(session.getRemoteAddress()));
            }
        });
        return s;
    }

    /** scp asks for a file's permissions; the default looks for a local file, and a share has none. */
    private static final org.apache.sshd.scp.common.ScpFileOpener SCP_FILES = new org.apache.sshd.scp.common.helpers.DefaultScpFileOpener() {
        @Override
        public Set<java.nio.file.attribute.PosixFilePermission> getLocalFilePermissions(org.apache.sshd.common.session.Session session, Path path, LinkOption... options) {
            return java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
        }

        @Override
        public org.apache.sshd.scp.common.ScpSourceStreamResolver createScpSourceStreamResolver(org.apache.sshd.common.session.Session session, Path path) throws IOException {
            java.nio.file.attribute.BasicFileAttributes a = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class);
            Set<java.nio.file.attribute.PosixFilePermission> perms = java.nio.file.attribute.PosixFilePermissions.fromString("rw-------");
            return new org.apache.sshd.scp.common.ScpSourceStreamResolver() {
                @Override public String getFileName() { return path.getFileName().toString(); }
                @Override public Path getEventListenerFilePath() { return path; }
                @Override public java.util.Collection<java.nio.file.attribute.PosixFilePermission> getPermissions() { return perms; }
                @Override public long getSize() { return a.size(); }

                @Override
                public org.apache.sshd.scp.common.helpers.ScpTimestampCommandDetails getTimestamp() {
                    return new org.apache.sshd.scp.common.helpers.ScpTimestampCommandDetails(a.lastModifiedTime().toMillis(), a.lastAccessTime().toMillis());
                }

                @Override
                public java.io.InputStream resolveSourceStream(org.apache.sshd.common.session.Session s, long length, Set<java.nio.file.attribute.PosixFilePermission> p, OpenOption... options) throws IOException {
                    return Files.newInputStream(path);
                }
            };
        }
    };

    private static final org.apache.sshd.sftp.server.SftpErrorStatusDataHandler ERRORS = new org.apache.sshd.sftp.server.SftpErrorStatusDataHandler() {
        @Override
        public String resolveErrorMessage(org.apache.sshd.sftp.server.SftpSubsystemEnvironment sftp, int id, Throwable e, int subStatus, int cmd, Object... args) {
            LOG.debug("SFTP command {} failed", cmd, e);
            return org.apache.sshd.sftp.server.SftpErrorStatusDataHandler.super.resolveErrorMessage(sftp, id, e, subStatus, cmd, args);
        }
    };

    /** Files are opened through the share file system's own channels (it has no local files to open). */
    private static final SftpFileSystemAccessor ACCESSOR = new SftpFileSystemAccessor() {
        @Override
        public SeekableByteChannel openFile(SftpSubsystemProxy subsystem, FileHandle handle, Path file, String name, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
            return Files.newByteChannel(file, options);
        }

        @Override
        public DirectoryStream<Path> openDirectory(SftpSubsystemProxy subsystem, DirectoryHandle handle, Path dir, String name, LinkOption... linkOptions) throws IOException {
            return Files.newDirectoryStream(dir);
        }
    };

    /** The partner a user name stands for (an access key id or an OAuth client id), when it may use SFTP now. */
    static S3ProxyStore.Key partner(String user) {
        if (user == null) return null;
        S3ProxyStore store = S3ProxyStore.get();
        S3ProxyStore.Key k = store.key(user);
        if (k == null) k = store.keyOfClient(user);
        return k != null && k.usable() && k.sftp ? k : null;
    }

    static String ip(SocketAddress a) {
        return a instanceof InetSocketAddress i && i.getAddress() != null ? i.getAddress().getHostAddress() : String.valueOf(a);
    }

    static boolean locked(String ip, long now) {
        long[] f = FAILURES.get(ip);
        return f != null && f[2] > now;
    }

    static void failed(String ip, long now) {
        if (FAILURES.size() > 50_000) FAILURES.values().removeIf(f -> f[2] < now && now - f[1] > LOCK_MS);
        FAILURES.compute(ip, (k, f) -> {
            if (f == null || now - f[1] > LOCK_MS) f = new long[]{0, now, 0};
            if (++f[0] >= MAX_FAILURES) f[2] = now + LOCK_MS;
            return f;
        });
    }

    private static boolean same(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static boolean password(String user, String password, ServerSession session) {
        String ip = ip(session.getClientAddress());
        long now = System.currentTimeMillis();
        if (locked(ip, now)) return false;
        S3ProxyStore store = S3ProxyStore.get();
        boolean ok;
        if (store.key(user) != null || ClientInfo.byClientId(user) == null) {
            String secret = store.keySecret(user);
            ok = same(password == null ? "" : password, secret == null ? NO_SECRET : secret) && secret != null;
        } else {
            ClientInfo.WrappeClientInfoRecord c = ClientInfo.byClientId(user);       // a ScaleGuard OAuth client: its id and secret
            ok = c.isUsable() && password != null && c.checkSecret(password);
        }
        ok = ok && partner(user) != null;
        if (!ok) {
            failed(ip, now);
            LOG.info("SFTP sign-in refused for {} from {}", user == null ? "" : user.replaceAll("[^A-Za-z0-9_.-]", "?"), ip);
        }
        return ok;
    }

    private static boolean publicKey(String user, PublicKey key, ServerSession session) {
        if (locked(ip(session.getClientAddress()), System.currentTimeMillis())) return false;
        S3ProxyStore.Key k = partner(user);
        if (k == null) return false;
        for (String line : k.sshKeys) {
            try {
                if (KeyUtils.compareKeys(publicKey(line), key)) return true;
            } catch (RuntimeException e) {
                // a saved line this version can't read: it matches nothing
            }
        }
        return false;
    }

    /** The key of one authorized_keys line; IllegalArgumentException when it isn't one. */
    static PublicKey publicKey(String line) {
        try {
            if (line.length() > 8192 || line.contains("\n")) throw new IllegalArgumentException();
            PublicKey k = AuthorizedKeyEntry.parseAuthorizedKeyEntry(line).resolvePublicKey(null, PublicKeyEntryResolver.FAILING);
            if (k == null) throw new IllegalArgumentException();
            return k;
        } catch (Exception e) {
            throw new IllegalArgumentException(line.startsWith("ssh-ed25519") ? "Ed25519 keys are not supported yet: use an ECDSA or RSA key (ssh-keygen -t ecdsa)"
                    : "that is not an SSH public key (it looks like: ecdsa-sha2-nistp256 AAAA… name)");
        }
    }
}
