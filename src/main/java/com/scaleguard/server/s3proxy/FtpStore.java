package com.scaleguard.server.s3proxy;

import org.apache.commons.net.ftp.FTP;
import org.apache.commons.net.ftp.FTPClient;
import org.apache.commons.net.ftp.FTPFile;
import org.apache.commons.net.ftp.FTPReply;
import org.apache.commons.net.ftp.FTPSClient;
import org.apache.commons.net.util.TrustManagerUtils;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * A folder on an existing FTP server. Encrypted (FTPS) unless the connection was saved as plain on purpose: plain FTP
 * sends its password and the files readable to anyone between this server and that one.
 */
final class FtpStore implements Store {

    /** {@code tls}: explicit (AUTH TLS on the usual port), implicit (TLS from the first byte) or none. */
    record Target(String host, int port, String user, String password, String tls, boolean verify) {}

    private final Target t;
    private final String base;

    FtpStore(Target t, String folder) {
        this.t = t;
        this.base = folder.isEmpty() ? "" : folder + "/";
    }

    /** One connection per operation: FTP servers of the kind this is for drop idle ones anyway. */
    private FTPClient open() throws IOException {
        FTPClient c;
        if ("none".equals(t.tls())) {
            c = new FTPClient();
        } else {
            FTPSClient s = new FTPSClient("implicit".equals(t.tls()));
            if (t.verify()) {
                try {
                    s.setTrustManager(TrustManagerUtils.getDefaultTrustManager(null));       // the certificate must chain to a known authority
                } catch (java.security.GeneralSecurityException e) {
                    throw new IOException(e);
                }
                s.setEndpointCheckingEnabled(true);                                          // and be for this host name
            } else {
                s.setTrustManager(TrustManagerUtils.getAcceptAllTrustManager());
            }
            c = s;
        }
        c.setConnectTimeout(15_000);
        c.setDefaultTimeout(30_000);
        c.setDataTimeout(java.time.Duration.ofSeconds(60));
        c.setControlEncoding("UTF-8");
        try {
            c.connect(t.host(), t.port());
            if (!FTPReply.isPositiveCompletion(c.getReplyCode()) || !c.login(t.user(), t.password())) throw new IOException("the FTP server refused the login");
            if (c instanceof FTPSClient s) {
                s.execPBSZ(0);
                s.execPROT("P");       // the files travel encrypted too, not only the password
            }
            c.enterLocalPassiveMode();
            c.setFileType(FTP.BINARY_FILE_TYPE);
            return c;
        } catch (IOException | RuntimeException e) {
            close(c);
            throw e instanceof IOException io && io.getMessage() != null && io.getMessage().startsWith("the FTP") ? io
                    : new IOException("the FTP server could not be reached or its certificate was not accepted");
        }
    }

    private static void close(FTPClient c) {
        try {
            if (c.isConnected()) {
                try {
                    c.logout();
                } catch (IOException ignored) {
                    // going away anyway
                }
                c.disconnect();
            }
        } catch (IOException ignored) {
            // nothing more to do with it
        }
    }

    private String real(String path) throws IOException {
        Store.plainName(path);
        String p = base + path;
        return p.isEmpty() ? "." : p;
    }

    private static Item item(FTPFile f, String name) {
        return new Item(name, f.isDirectory(), Math.max(0, f.getSize()), f.getTimestamp() == null ? 0 : f.getTimestamp().getTimeInMillis());
    }

    private static void ok(boolean done, FTPClient c) throws IOException {
        if (!done) throw new IOException("the FTP server refused the request (" + c.getReplyCode() + ")");
    }

    @Override
    public List<Item> list(String dir) throws IOException {
        FTPClient c = open();
        try {
            List<Item> out = new ArrayList<>();
            for (FTPFile f : c.listFiles(real(dir))) {
                if (f == null || f.getName() == null) continue;
                String name = f.getName().substring(f.getName().lastIndexOf('/') + 1);
                if (name.isEmpty() || name.equals(".") || name.equals("..")) continue;
                out.add(item(f, name));
                if (out.size() >= ShareFiles.MAX_LIST) break;
            }
            return out;
        } finally {
            close(c);
        }
    }

    @Override
    public Item stat(String path) throws IOException {
        if (path.isEmpty()) return new Item("", true, 0, 0);
        int cut = path.lastIndexOf('/');
        String name = path.substring(cut + 1);
        // not every server knows the command for one file, every server can list the folder it is in
        for (Item i : list(cut < 0 ? "" : path.substring(0, cut))) if (i.name().equals(name)) return i;
        return null;
    }

    @Override
    public InputStream read(String path, long from) throws IOException {
        FTPClient c = open();
        try {
            if (from > 0) c.setRestartOffset(from);
            InputStream in = c.retrieveFileStream(real(path));
            if (in == null) {
                int code = c.getReplyCode();
                close(c);
                if (code == 550) throw new java.nio.file.NoSuchFileException(path);
                throw new IOException("the FTP server refused the request (" + code + ")");
            }
            return new FilterInputStream(in) {
                @Override
                public void close() throws IOException {
                    try {
                        super.close();
                        c.completePendingCommand();
                    } finally {
                        FtpStore.close(c);
                    }
                }
            };
        } catch (RuntimeException e) {
            close(c);
            throw e;
        }
    }

    @Override
    public void write(String path, Path file) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            store(path, in);
        }
    }

    @Override
    public void write(String path, byte[] data) throws IOException {
        store(path, new java.io.ByteArrayInputStream(data));
    }

    private void store(String path, InputStream in) throws IOException {
        FTPClient c = open();
        try {
            ok(c.storeFile(real(path), in), c);
        } finally {
            close(c);
        }
    }

    @Override
    public void delete(String path) throws IOException {
        FTPClient c = open();
        try {
            ok(c.deleteFile(real(path)), c);
        } finally {
            close(c);
        }
    }

    @Override
    public void rmdir(String path) throws IOException {
        if (!list(path).isEmpty()) throw new DirectoryNotEmptyException(path);
        FTPClient c = open();
        try {
            ok(c.removeDirectory(real(path)), c);
        } finally {
            close(c);
        }
    }

    @Override
    public void mkdir(String path) throws IOException {
        FTPClient c = open();
        try {
            ok(c.makeDirectory(real(path)), c);
        } finally {
            close(c);
        }
    }

    @Override
    public void rename(String from, String to) throws IOException {
        FTPClient c = open();
        try {
            ok(c.rename(real(from), real(to)), c);
        } finally {
            close(c);
        }
    }
}
