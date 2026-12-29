package com.scaleguard.server.s3proxy;

import com.scaleguard.server.analytics.AccessRecord;
import org.apache.sshd.common.file.util.BaseFileSystem;
import org.apache.sshd.common.file.util.BasePath;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.NonReadableChannelException;
import java.nio.channels.NonWritableChannelException;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.ClosedFileSystemException;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileStore;
import java.nio.file.FileSystem;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.OpenOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributeView;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.FileAttributeView;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.UserPrincipalLookupService;
import java.nio.file.spi.FileSystemProvider;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What a partner sees over SFTP and SCP: a folder per share, and inside it the objects of the share's folder in the real
 * bucket. Every operation looks the partner's key up again and goes through the same name and rights checks as an S3
 * request, so switching a key off ends a session that is already open.
 */
final class ShareFiles {

    /** S3 takes at most this much in one upload; a partner's file can't be bigger. */
    static final long MAX_UPLOAD = Long.getLong("scaleguard.s3proxy.sftpMaxBytes", 5L * 1024 * 1024 * 1024);
    /** A folder listing stops here. */
    static final int MAX_LIST = 100_000;
    static final Provider PROVIDER = new Provider();

    private ShareFiles() {}

    static final class Fs extends BaseFileSystem<P> {
        final String keyId, clientIp;
        private volatile boolean open = true;

        Fs(String keyId, String clientIp) {
            super(PROVIDER);
            this.keyId = keyId;
            this.clientIp = clientIp;
        }

        @Override
        protected P create(String root, List<String> names) {
            return new P(this, root, names);
        }

        @Override
        public void close() {
            open = false;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public Set<String> supportedFileAttributeViews() {
            return Set.of("basic");
        }

        @Override
        public UserPrincipalLookupService getUserPrincipalLookupService() {
            throw new UnsupportedOperationException();
        }
    }

    static final class P extends BasePath<P, Fs> {
        /** Size and time when the path came out of a listing, so showing a folder doesn't ask the bucket about every file. */
        Attrs known;

        P(Fs fs, String root, List<String> names) {
            super(fs, root, names);
        }

        @Override
        public P toRealPath(LinkOption... options) {
            return toAbsolutePath().normalize();
        }
    }

    record Attrs(boolean dir, long length, long modified) implements BasicFileAttributes {
        static final Attrs DIR = new Attrs(true, 0, 0);

        @Override public FileTime lastModifiedTime() { return FileTime.fromMillis(modified); }
        @Override public FileTime lastAccessTime() { return lastModifiedTime(); }
        @Override public FileTime creationTime() { return lastModifiedTime(); }
        @Override public boolean isRegularFile() { return !dir; }
        @Override public boolean isDirectory() { return dir; }
        @Override public boolean isSymbolicLink() { return false; }
        @Override public boolean isOther() { return false; }
        @Override public long size() { return length; }
        @Override public Object fileKey() { return null; }
    }

    /** Where a path leads: nothing for "/", else a share and the object's name in it ("" for the share itself). */
    record Loc(P path, S3ProxyStore.Key key, S3ProxyStore.Share share, Store store, String object, List<String> rights) {

        void need(String right, String what) throws IOException {
            if (rights.contains(right)) return;
            audit(this, what, 403, 0, 0);
            throw new AccessDeniedException(path.toString(), null, "this access may not " + right + " here");
        }
    }

    record Entry(String key, long size, long modified) {}

    record Page(List<Entry> files, List<String> folders, String next) {}

    /** One line in the access log per file operation, so SFTP shows in a partner's activity like S3 does. */
    static void audit(Loc l, String method, int status, long in, long out) {
        AccessRecord r = new AccessRecord();
        r.clientIp = l.path.getFileSystem().clientIp;
        r.method = method;
        r.host = "sftp";
        r.path = l.path.toString();
        r.protocol = "SFTP";
        r.tls = true;
        r.backend = "s3:" + (l.share == null ? "-" : l.share.name) + " " + l.key.id;
        r.bytesIn = in;
        r.bytesOut = out;
        r.finish(status, "s3");
    }

    static Page parseList(byte[] xml) throws IOException {
        try {
            DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);     // the answer comes from outside: no entities
            f.setXIncludeAware(false);
            f.setExpandEntityReferences(false);
            Document d = f.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(xml));
            List<Entry> files = new ArrayList<>();
            List<String> folders = new ArrayList<>();
            NodeList c = d.getElementsByTagName("Contents");
            for (int i = 0; i < c.getLength(); i++) {
                Element e = (Element) c.item(i);
                String time = text(e, "LastModified");
                files.add(new Entry(text(e, "Key"), Long.parseLong(text(e, "Size").isEmpty() ? "0" : text(e, "Size")), time.isEmpty() ? 0 : java.time.Instant.parse(time).toEpochMilli()));
            }
            NodeList p = d.getElementsByTagName("CommonPrefixes");
            for (int i = 0; i < p.getLength(); i++) folders.add(text((Element) p.item(i), "Prefix"));
            String next = text(d.getDocumentElement(), "NextContinuationToken");
            return new Page(files, folders, next.isEmpty() ? null : next);
        } catch (IOException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException("the storage sent a list that can't be read");
        }
    }

    private static String text(Element e, String tag) {
        NodeList n = e.getElementsByTagName(tag);
        return n.getLength() == 0 ? "" : n.item(0).getTextContent();
    }

    static final class Provider extends FileSystemProvider {

        @Override
        public String getScheme() {
            return "sgshare";
        }

        @Override
        public FileSystem newFileSystem(URI uri, Map<String, ?> env) {
            throw new UnsupportedOperationException();
        }

        @Override
        public FileSystem getFileSystem(URI uri) {
            throw new UnsupportedOperationException();
        }

        @Override
        public Path getPath(URI uri) {
            throw new UnsupportedOperationException();
        }

        Loc loc(Path path) throws IOException {
            if (!(path instanceof P raw)) throw new java.nio.file.ProviderMismatchException();
            P p = raw.toAbsolutePath().normalize();
            if (raw.known != null && p.equals(raw)) p.known = raw.known;
            Fs fs = p.getFileSystem();
            if (!fs.isOpen()) throw new ClosedFileSystemException();
            S3ProxyStore store = S3ProxyStore.get();
            S3ProxyStore.Key key = store.key(fs.keyId);
            if (key == null || !key.usable() || !key.sftp) throw new AccessDeniedException(p.toString(), null, "this access has ended");
            S3ProxyHandler.Target t;
            try {
                t = S3ProxyHandler.target(p.toString());
            } catch (S3ProxyHandler.Refused e) {
                throw new AccessDeniedException(p.toString(), null, e.getMessage());
            }
            if (t.share().isEmpty()) return new Loc(p, key, null, null, "", List.of());
            S3ProxyStore.Share share = store.share(t.share());
            List<String> rights = key.grants.get(t.share());
            // a share the key has nothing to do with looks the same as one that doesn't exist
            if (share == null || rights == null || rights.isEmpty() || t.share().equals(".") || t.share().equals("..")) throw new NoSuchFileException(p.toString());
            Store files = store.files(share);
            if (files == null) throw new IOException("this share is not set up completely");
            return new Loc(p, key, share, files, t.key(), rights);
        }

        Attrs stat(Loc l) throws IOException {
            if (l.share == null || l.object.isEmpty()) return Attrs.DIR;
            if (l.path.known != null) return l.path.known;
            // a partner who may neither read nor list learns nothing about what is there
            Store.Item i = l.rights.contains("read") || l.rights.contains("list") ? l.store.stat(l.object) : null;
            if (i == null) throw new NoSuchFileException(l.path.toString());
            return i.dir() ? Attrs.DIR : new Attrs(false, i.size(), i.modified());
        }

        @Override
        @SuppressWarnings("unchecked")
        public <A extends BasicFileAttributes> A readAttributes(Path path, Class<A> type, LinkOption... options) throws IOException {
            if (type != BasicFileAttributes.class) throw new UnsupportedOperationException();
            return (A) stat(loc(path));
        }

        @Override
        public Map<String, Object> readAttributes(Path path, String attributes, LinkOption... options) throws IOException {
            if (attributes.contains(":") && !attributes.startsWith("basic:")) throw new UnsupportedOperationException(attributes);
            Attrs a = stat(loc(path));
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("lastModifiedTime", a.lastModifiedTime());
            m.put("lastAccessTime", a.lastAccessTime());
            m.put("creationTime", a.creationTime());
            m.put("size", a.size());
            m.put("isRegularFile", a.isRegularFile());
            m.put("isDirectory", a.isDirectory());
            m.put("isSymbolicLink", false);
            m.put("isOther", false);
            // sftp clients show these; without them the library looks for a local file
            m.put("permissions", java.nio.file.attribute.PosixFilePermissions.fromString(a.isDirectory() ? "rwx------" : "rw-------"));
            return m;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V extends FileAttributeView> V getFileAttributeView(Path path, Class<V> type, LinkOption... options) {
            if (type != BasicFileAttributeView.class) return null;
            return (V) new BasicFileAttributeView() {
                @Override public String name() { return "basic"; }
                @Override public BasicFileAttributes readAttributes() throws IOException { return stat(loc(path)); }
                @Override public void setTimes(FileTime modified, FileTime accessed, FileTime created) { }       // a bucket keeps its own times
            };
        }

        @Override
        public void setAttribute(Path path, String attribute, Object value, LinkOption... options) {
            if (attribute.contains(":") && !attribute.startsWith("basic:")) throw new UnsupportedOperationException(attribute);
        }

        @Override
        public void checkAccess(Path path, AccessMode... modes) throws IOException {
            stat(loc(path));
        }

        @Override
        public DirectoryStream<Path> newDirectoryStream(Path dir, DirectoryStream.Filter<? super Path> filter) throws IOException {
            Loc l = loc(dir);
            List<Path> out = new ArrayList<>();
            if (l.share == null) {
                l.key.grants.forEach((name, rights) -> {
                    if (!rights.isEmpty() && S3ProxyStore.get().share(name) != null) {
                        P child = l.path.resolve(name);
                        child.known = Attrs.DIR;
                        out.add(child);
                    }
                });
            } else {
                l.need("list", "LIST");
                for (Store.Item item : l.store.list(l.object)) {
                    P child = l.path.resolve(item.name());
                    child.known = item.dir() ? Attrs.DIR : new Attrs(false, item.size(), item.modified());
                    out.add(child);
                }
                audit(l, "LIST", 200, 0, 0);
            }
            List<Path> shown = new ArrayList<>();
            for (Path p : out) if (filter == null || filter.accept(p)) shown.add(p);
            return new DirectoryStream<>() {
                @Override public Iterator<Path> iterator() { return shown.iterator(); }
                @Override public void close() { }
            };
        }

        @Override
        public void createDirectory(Path dir, FileAttribute<?>... attrs) throws IOException {
            Loc l = loc(dir);
            if (l.share == null || l.object.isEmpty()) throw new AccessDeniedException(dir.toString(), null, "folders can only be made inside a share");
            l.need("write", "MKDIR");
            try {
                stat(l);
                throw new FileAlreadyExistsException(dir.toString());
            } catch (NoSuchFileException fine) {
                // not there yet
            }
            try {
                l.store.mkdir(l.object);
            } catch (IOException e) {
                audit(l, "MKDIR", 502, 0, 0);
                throw e;
            }
            audit(l, "MKDIR", 200, 0, 0);
        }

        @Override
        public void delete(Path path) throws IOException {
            Loc l = loc(path);
            if (l.share == null || l.object.isEmpty()) throw new AccessDeniedException(path.toString(), null, "a share can't be deleted here");
            l.need("delete", "DELETE");
            boolean dir = stat(l).isDirectory();
            try {
                if (dir) l.store.rmdir(l.object);
                else l.store.delete(l.object);
            } catch (DirectoryNotEmptyException e) {
                throw new DirectoryNotEmptyException(path.toString());
            } catch (IOException e) {
                audit(l, "DELETE", 502, 0, 0);
                throw e;
            }
            audit(l, "DELETE", 200, 0, 0);
        }

        /** Rename of one file inside a share. */
        @Override
        public void move(Path source, Path target, CopyOption... options) throws IOException {
            Loc from = loc(source), to = loc(target);
            if (from.share == null || to.share == null || !from.share.name.equals(to.share.name) || from.object.isEmpty() || to.object.isEmpty())
                throw new AccessDeniedException(source.toString(), target.toString(), "files can only be renamed inside one share");
            from.need("read", "MOVE");
            from.need("delete", "MOVE");
            to.need("write", "MOVE");
            if (stat(from).isDirectory()) throw new AccessDeniedException(source.toString(), target.toString(), "folders can't be renamed");
            try {
                from.store.rename(from.object, to.object);
            } catch (IOException e) {
                audit(from, "MOVE", 502, 0, 0);
                throw e;
            }
            audit(from, "MOVE", 200, 0, 0);
        }

        @Override
        public void copy(Path source, Path target, CopyOption... options) {
            throw new UnsupportedOperationException("copy");
        }

        @Override
        public boolean isSameFile(Path a, Path b) {
            return a.toAbsolutePath().normalize().equals(b.toAbsolutePath().normalize());
        }

        @Override
        public boolean isHidden(Path path) {
            return false;
        }

        @Override
        public FileStore getFileStore(Path path) {
            throw new UnsupportedOperationException();
        }

        @Override
        public SeekableByteChannel newByteChannel(Path path, Set<? extends OpenOption> options, FileAttribute<?>... attrs) throws IOException {
            Loc l = loc(path);
            if (l.share == null || l.object.isEmpty()) throw new AccessDeniedException(path.toString(), null, "that is a folder");
            boolean write = options.contains(StandardOpenOption.WRITE) || options.contains(StandardOpenOption.APPEND) || options.contains(StandardOpenOption.CREATE)
                    || options.contains(StandardOpenOption.CREATE_NEW);
            if (!write) {
                l.need("read", "GET");
                l.path.known = null;       // the size must be the object's size now
                Attrs a = stat(l);
                if (a.isDirectory()) throw new AccessDeniedException(path.toString(), null, "that is a folder");
                return new Reader(l, a.size());
            }
            l.need("write", "PUT");
            // an object is written as a whole: there is nothing to append to or to change in place
            if (options.contains(StandardOpenOption.APPEND) || options.contains(StandardOpenOption.READ))
                throw new AccessDeniedException(path.toString(), null, "files are uploaded as a whole: resuming or changing part of a file is not possible");
            return new Writer(l);
        }
    }

    /** Reads an object front to back with one request; a jump to another place starts a new one from there. */
    static final class Reader implements SeekableByteChannel {
        private final Loc l;
        private final long size;
        private long pos, at = -1, sent;
        private InputStream in;
        private boolean open = true;

        Reader(Loc l, long size) {
            this.l = l;
            this.size = size;
        }

        @Override
        public synchronized int read(ByteBuffer dst) throws IOException {
            if (!open) throw new java.nio.channels.ClosedChannelException();
            if (pos >= size || !dst.hasRemaining()) return pos >= size ? -1 : 0;
            if (in == null || at != pos) {
                if (in != null) in.close();
                in = l.store.read(l.object, pos);
                at = pos;
            }
            byte[] buf = new byte[Math.min(dst.remaining(), 65536)];
            int n = in.read(buf);
            if (n <= 0) return -1;
            dst.put(buf, 0, n);
            pos += n;
            at = pos;
            sent += n;
            return n;
        }

        @Override public int write(ByteBuffer src) { throw new NonWritableChannelException(); }
        @Override public long position() { return pos; }
        @Override public synchronized SeekableByteChannel position(long p) { pos = p; return this; }
        @Override public long size() { return size; }
        @Override public SeekableByteChannel truncate(long s) { throw new NonWritableChannelException(); }
        @Override public boolean isOpen() { return open; }

        @Override
        public synchronized void close() throws IOException {
            if (!open) return;
            open = false;
            if (in != null) in.close();
            audit(l, "GET", 200, 0, sent);
        }
    }

    /** Collects an upload in a private temporary file and sends it to the bucket as one object when the client closes it. */
    static final class Writer implements SeekableByteChannel {
        private final Loc l;
        private final Path tmp;
        private final FileChannel ch;
        private boolean open = true;

        Writer(Loc l) throws IOException {
            this.l = l;
            this.tmp = Files.createTempFile("sg-share-", ".part");      // readable by this server's user only
            this.ch = FileChannel.open(tmp, StandardOpenOption.WRITE);
        }

        @Override
        public synchronized int write(ByteBuffer src) throws IOException {
            if (!open) throw new java.nio.channels.ClosedChannelException();
            if (ch.position() + src.remaining() > MAX_UPLOAD) throw new IOException("the file is larger than uploads may be");
            return ch.write(src);
        }

        @Override public int read(ByteBuffer dst) { throw new NonReadableChannelException(); }
        @Override public synchronized long position() throws IOException { return ch.position(); }
        @Override public synchronized SeekableByteChannel position(long p) throws IOException { ch.position(p); return this; }
        @Override public synchronized long size() throws IOException { return ch.size(); }
        @Override public synchronized SeekableByteChannel truncate(long s) throws IOException { ch.truncate(s); return this; }
        @Override public boolean isOpen() { return open; }

        @Override
        public synchronized void close() throws IOException {
            if (!open) return;
            open = false;
            long length = 0;
            int status = 500;
            try {
                length = ch.size();
                ch.close();
                // the partner's rights may have ended while the file was coming in
                S3ProxyStore.Key now = S3ProxyStore.get().key(l.key.id);
                List<String> rights = now == null || !now.usable() || !now.sftp ? null : now.grants.get(l.share.name);
                if (rights == null || !rights.contains("write")) {
                    status = 403;
                    throw new AccessDeniedException(l.path.toString(), null, "this access has ended");
                }
                status = 502;
                l.store.write(l.object, tmp);
                status = 200;
            } finally {
                Files.deleteIfExists(tmp);
                audit(l, "PUT", status, length, 0);
            }
        }
    }
}
