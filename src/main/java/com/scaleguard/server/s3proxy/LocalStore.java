package com.scaleguard.server.s3proxy;

import com.scaleguard.server.licencing.licensing.LicenceUtil;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.AccessDeniedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.List;

/**
 * A folder on this server: a local disk or anything mounted into it (NFS, SMB, an attached volume). Nothing outside the
 * folder can be reached: not by a name with "..", and not through a link inside the folder that points out of it.
 */
final class LocalStore implements Store {

    private final Path base, root;

    /** {@code dir} is the saved folder (absolute), {@code folder} the share's folder inside it ("" = all of it). */
    LocalStore(String dir, String folder) {
        this.base = Path.of(dir).toAbsolutePath().normalize();
        this.root = folder.isEmpty() ? base : base.resolve(folder).normalize();
    }

    /** Why a folder may not be used as storage, or null. System folders and this server's own data are never offered. */
    static String refuse(String dir) {
        if (dir == null || !dir.startsWith("/") && !dir.matches("[A-Za-z]:[\\\\/].*")) return "enter the folder's full path, such as /mnt/shared";
        Path real;
        try {
            real = Path.of(dir).toRealPath();
        } catch (IOException | RuntimeException e) {
            return "that folder does not exist on this server";
        }
        if (!Files.isDirectory(real)) return "that is not a folder";
        if (real.getParent() == null) return "the whole disk can't be a storage system; choose a folder";
        for (String system : new String[]{"/proc", "/sys", "/dev", "/etc", "/boot", "/bin", "/sbin", "/usr", "/lib", "/lib64", "/run", "/var/run", "/root",
                "/private/etc", "/private/var/run", "/System", "/Library", "/Windows"}) {
            if (real.startsWith(system)) return "system folders can't be a storage system";
        }
        try {
            Path data = Path.of(LicenceUtil.dataDir()).toRealPath();
            // ScaleGuard's own settings, keys and certificates must never be readable through a share
            if (real.startsWith(data) || data.startsWith(real)) return "that folder holds this server's own data; choose another";
        } catch (IOException | RuntimeException e) {
            // no data folder to protect
        }
        return null;
    }

    /** The real place of a name, or AccessDeniedException when the name or a link on the way leads out of the share's folder. */
    private Path at(String path) throws IOException {
        Store.plainName(path);
        Path p = path.isEmpty() ? root : root.resolve(path).normalize();
        if (!p.startsWith(root) || !root.startsWith(base)) throw new AccessDeniedException(path);
        // links are followed by the file system, so the nearest thing that exists is resolved and must still be inside
        Path there = p;
        while (there != null && !Files.exists(there, LinkOption.NOFOLLOW_LINKS)) there = there.getParent();
        if (there == null) throw new NoSuchFileException(path);
        Path real;
        try {
            real = there.toRealPath();
        } catch (NoSuchFileException e) {
            throw new AccessDeniedException(path);       // a link to nowhere
        }
        Path realBase = base.toRealPath();
        Path allowed = Files.exists(root) ? root.toRealPath() : realBase.resolve(base.relativize(root));
        if (!allowed.startsWith(realBase)) throw new AccessDeniedException(path);
        boolean inside = real.startsWith(allowed) || (allowed.startsWith(real) && real.startsWith(realBase));       // the second: the share's folder is still to be made
        if (!inside) throw new AccessDeniedException(path);
        return p;
    }

    private static Item item(Path p, String name) throws IOException {
        BasicFileAttributes a = Files.readAttributes(p, BasicFileAttributes.class);
        return new Item(name, a.isDirectory(), a.isDirectory() ? 0 : a.size(), a.lastModifiedTime().toMillis());
    }

    @Override
    public List<Item> list(String dir) throws IOException {
        Path d = at(dir);
        if (!Files.isDirectory(d)) throw new NoSuchFileException(dir);
        List<Item> out = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(d)) {
            for (Path child : s) {
                String name = child.getFileName().toString();
                try {
                    at(dir.isEmpty() ? name : dir + "/" + name);        // a link that leads out, or a name that isn't plain, is not shown
                    out.add(item(child, name));
                } catch (IOException | IllegalArgumentException e) {
                    continue;
                }
                if (out.size() >= ShareFiles.MAX_LIST) break;
            }
        }
        return out;
    }

    @Override
    public Item stat(String path) throws IOException {
        Path p;
        try {
            p = at(path);
        } catch (NoSuchFileException e) {
            return null;
        }
        return Files.exists(p) ? item(p, path.substring(path.lastIndexOf('/') + 1)) : null;
    }

    @Override
    public InputStream read(String path, long from) throws IOException {
        Path p = at(path);
        if (!Files.isRegularFile(p)) throw new NoSuchFileException(path);
        FileChannel ch = FileChannel.open(p, StandardOpenOption.READ);
        try {
            ch.position(from);
            return Channels.newInputStream(ch);
        } catch (IOException | RuntimeException e) {
            ch.close();
            throw e;
        }
    }

    /** Written beside its final name and moved into place, so nobody reads half a file. */
    private void put(String path, IOWork fill) throws IOException {
        Path p = at(path);
        if (path.isEmpty() || Files.isDirectory(p)) throw new AccessDeniedException(path);
        Files.createDirectories(p.getParent());
        at(path);       // the folders just made are inside too
        Path tmp = Files.createTempFile(p.getParent(), ".sg-", ".part");
        try {
            fill.to(tmp);
            Files.move(tmp, p, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private interface IOWork {
        void to(Path tmp) throws IOException;
    }

    @Override
    public void write(String path, Path file) throws IOException {
        put(path, tmp -> Files.copy(file, tmp, StandardCopyOption.REPLACE_EXISTING));
    }

    @Override
    public void write(String path, byte[] data) throws IOException {
        put(path, tmp -> Files.write(tmp, data));
    }

    @Override
    public void delete(String path) throws IOException {
        Path p = at(path);
        if (path.isEmpty() || Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) throw new AccessDeniedException(path);
        Files.delete(p);
    }

    @Override
    public void rmdir(String path) throws IOException {
        Path p = at(path);
        if (path.isEmpty() || !Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) throw new AccessDeniedException(path);
        Files.delete(p);        // DirectoryNotEmptyException when it isn't empty
    }

    @Override
    public void mkdir(String path) throws IOException {
        if (path.isEmpty()) throw new AccessDeniedException(path);
        Files.createDirectories(at(path));
    }

    @Override
    public void rename(String from, String to) throws IOException {
        Path a = at(from), b = at(to);
        if (from.isEmpty() || to.isEmpty() || !Files.isRegularFile(a)) throw new AccessDeniedException(from);
        Files.createDirectories(b.getParent());
        Files.move(a, b, StandardCopyOption.REPLACE_EXISTING);
    }
}
