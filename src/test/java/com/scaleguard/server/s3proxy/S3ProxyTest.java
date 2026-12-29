package com.scaleguard.server.s3proxy;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.TreeMap;

import static org.junit.Assert.*;

public class S3ProxyTest {

    private static final String SECRET = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", EMPTY = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private static boolean verify(String signature, String signed, String path, String query, Map<String, String> headers) {
        SigV4.Auth a = SigV4.parse("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request,SignedHeaders=" + signed + ",Signature=" + signature);
        return SigV4.verify(a, SECRET, "GET", path, query, headers::get, EMPTY);
    }

    /** The two GET examples of AWS's own Signature V4 documentation for S3. */
    @Test
    public void acceptsAwsExamplesAndNothingElse() {
        Map<String, String> h = new TreeMap<>(Map.of("host", "examplebucket.s3.amazonaws.com", "range", "bytes=0-9", "x-amz-content-sha256", EMPTY, "x-amz-date", "20130524T000000Z"));
        String get = "f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41";
        assertTrue(verify(get, "host;range;x-amz-content-sha256;x-amz-date", "/test.txt", "", h));
        assertFalse(verify(get, "host;range;x-amz-content-sha256;x-amz-date", "/other.txt", "", h));
        assertFalse(verify(get.replace('f', 'e'), "host;range;x-amz-content-sha256;x-amz-date", "/test.txt", "", h));
        h.put("range", "bytes=0-99");
        assertFalse(verify(get, "host;range;x-amz-content-sha256;x-amz-date", "/test.txt", "", h));
        h.remove("range");
        String list = "34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7";
        assertTrue(verify(list, "host;x-amz-content-sha256;x-amz-date", "/", "prefix=J&max-keys=2", h));
        assertFalse(verify(list, "host;x-amz-content-sha256;x-amz-date", "/", "prefix=K&max-keys=2", h));
        assertFalse("a header named as signed must be there", verify(list, "host;x-amz-content-sha256;x-amz-date;x-extra", "/", "prefix=J&max-keys=2", h));
        assertNull(SigV4.parse("Bearer abc"));
        assertNull("another service's scope", SigV4.parse("AWS4-HMAC-SHA256 Credential=AK/20130524/us-east-1/ec2/aws4_request,SignedHeaders=host,Signature=" + get));
    }

    @Test
    public void encodesNamesTheAwsWay() {
        assertEquals("/a%20b/%C3%A9%2B~.txt", SigV4.canonicalPath("/a%20b/é+~.txt"));
        assertEquals("a=1&a=2&b=%2F", SigV4.canonicalQuery("b=%2f&a=2&a=1"));
        assertEquals("location=", SigV4.canonicalQuery("location"));
    }

    @Test
    public void unwrapsChunkedUploads() {
        Map<String, String> trailers = new TreeMap<>();
        byte[] data = SigV4.unchunk("5\r\nhello\r\n6;chunk-signature=ab\r\n world\r\n0\r\nx-amz-checksum-crc32:DUoRhQ==\r\n\r\n".getBytes(StandardCharsets.US_ASCII), trailers);
        assertEquals("hello world", new String(data, StandardCharsets.US_ASCII));
        assertEquals("DUoRhQ==", trailers.get("x-amz-checksum-crc32"));
        for (String bad : new String[]{"5\r\nhel", "zz\r\nhello\r\n0\r\n\r\n", "ffffffff\r\nhello\r\n0\r\n\r\n", "5\r\nhelloXX0\r\n\r\n", "hello"}) {
            try {
                SigV4.unchunk(bad.getBytes(StandardCharsets.US_ASCII), trailers);
                fail(bad);
            } catch (IllegalArgumentException expected) {
            }
        }
    }

    @Test
    public void readsShareAndObjectFromThePath() {
        assertEquals(new S3ProxyHandler.Target("inbox", "a/b.txt"), S3ProxyHandler.target("/inbox/a/b.txt"));
        assertEquals(new S3ProxyHandler.Target("inbox", ""), S3ProxyHandler.target("/inbox"));
        assertEquals(new S3ProxyHandler.Target("", ""), S3ProxyHandler.target("/"));
        for (String bad : new String[]{"/inbox/../other/x", "/inbox/a/./b", "/inbox/a/.."}) {
            try {
                S3ProxyHandler.target(bad);
                fail(bad);
            } catch (S3ProxyHandler.Refused expected) {
                assertEquals(400, expected.status);
            }
        }
    }

    @Test
    public void listsHideTheRealBucketAndFolder() {
        String xml = "<ListBucketResult><Name>real-bucket</Name><Prefix>partners/acme/</Prefix><StartAfter>partners/acme/a</StartAfter>"
                + "<Contents><Key>partners/acme/in/partners/acme/x.csv</Key></Contents><Contents><Key>partners%2Facme%2Fy.csv</Key></Contents>"
                + "<CommonPrefixes><Prefix>partners/acme/in/</Prefix></CommonPrefixes></ListBucketResult>";
        assertEquals("<ListBucketResult><Name>inbox</Name><Prefix></Prefix><StartAfter>a</StartAfter>"
                + "<Contents><Key>in/partners/acme/x.csv</Key></Contents><Contents><Key>y.csv</Key></Contents>"
                + "<CommonPrefixes><Prefix>in/</Prefix></CommonPrefixes></ListBucketResult>", S3ProxyHandler.rewriteList(xml, "inbox", "partners/acme/"));
        assertTrue(S3ProxyHandler.rewriteList(xml, "inbox", "").contains("<Key>partners/acme/in/"));
    }

    @Test
    public void wrongPasswordsLockAnAddressOutForAWhile() {
        String ip = "203.0.113.77";
        long now = 1_000_000;
        for (int i = 0; i < Lockout.MAX_FAILURES - 1; i++) Lockout.failed(ip, now + i);
        assertFalse(Lockout.locked(ip, now + 10));
        Lockout.failed(ip, now + 10);
        assertTrue(Lockout.locked(ip, now + 11));
        assertFalse("another address is not affected", Lockout.locked("203.0.113.78", now + 11));
        assertFalse(Lockout.locked(ip, now + 11 + Lockout.LOCK_MS));
        Lockout.failed(ip, now + 20 + Lockout.LOCK_MS);       // an old streak doesn't count against a new one
        assertFalse(Lockout.locked(ip, now + 21 + Lockout.LOCK_MS));
    }

    @Test
    public void readsBucketListsAndRefusesEntities() throws Exception {
        ShareFiles.Page p = ShareFiles.parseList(("<ListBucketResult><Contents><Key>a/b &amp; c.txt</Key><LastModified>2026-01-01T00:00:00.000Z</LastModified><Size>12</Size></Contents>"
                + "<CommonPrefixes><Prefix>a/dir/</Prefix></CommonPrefixes><NextContinuationToken>tok</NextContinuationToken></ListBucketResult>").getBytes(StandardCharsets.UTF_8));
        assertEquals("a/b & c.txt", p.files().get(0).key());
        assertEquals(12, p.files().get(0).size());
        assertEquals(1767225600000L, p.files().get(0).modified());
        assertEquals(java.util.List.of("a/dir/"), p.folders());
        assertEquals("tok", p.next());
        try {
            ShareFiles.parseList("<!DOCTYPE x [<!ENTITY e SYSTEM \"file:///etc/passwd\">]><ListBucketResult><Contents><Key>&e;</Key></Contents></ListBucketResult>".getBytes(StandardCharsets.UTF_8));
            fail("a list with a document type must be refused");
        } catch (java.io.IOException expected) {
        }
    }

    @Test
    public void acceptsOnlyRealSshPublicKeys() {
        for (String bad : new String[]{"not a key", "ssh-rsa", "ssh-rsa AAAA", "ecdsa-sha2-nistp256 AAAA\nssh-rsa BBBB"}) {
            try {
                SftpGate.publicKey(bad);
                fail(bad);
            } catch (IllegalArgumentException expected) {
            }
        }
    }

    /** A storage in memory: names with a slash at the end are folders. */
    private static final class Mem implements Store {
        final java.util.TreeMap<String, byte[]> files = new java.util.TreeMap<>();

        @Override
        public java.util.List<Item> list(String dir) {
            String prefix = dir.isEmpty() ? "" : dir + "/";
            java.util.List<Item> out = new java.util.ArrayList<>();
            for (String k : files.keySet()) {
                if (!k.startsWith(prefix) || k.equals(prefix)) continue;
                String rest = k.substring(prefix.length()), name = rest.split("/")[0];
                if (rest.indexOf('/') >= 0 && rest.indexOf('/') < rest.length() - 1) continue;      // deeper
                out.add(new Item(name, rest.endsWith("/"), files.get(k).length, 0));
            }
            return out;
        }

        @Override public Item stat(String path) { return files.containsKey(path) ? new Item(path, false, 0, 0) : files.containsKey(path + "/") ? new Item(path, true, 0, 0) : null; }
        @Override public java.io.InputStream read(String path, long from) { return new java.io.ByteArrayInputStream(files.get(path)); }
        @Override public void write(String path, java.nio.file.Path file) { }
        @Override public void write(String path, byte[] data) { files.put(path, data); }
        @Override public void delete(String path) { files.remove(path); }
        @Override public void mkdir(String path) { files.put(path + "/", new byte[0]); }
        @Override public void rename(String from, String to) { files.put(to, files.remove(from)); }

        @Override
        public void rmdir(String path) throws java.io.IOException {
            if (!list(path).isEmpty()) throw new java.nio.file.DirectoryNotEmptyException(path);
            files.remove(path + "/");
        }
    }

    @Test
    public void deletesAFolderWithEverythingInItAndNothingElse() throws Exception {
        Mem m = new Mem();
        for (String d : new String[]{"a", "a/b", "a/b/c", "ab", "keep"}) m.mkdir(d);
        for (String f : new String[]{"a/1.txt", "a/b/2.txt", "a/b/c/3.txt", "ab/4.txt", "keep/5.txt", "a.txt"}) m.write(f, new byte[1]);
        S3ProxyHandler.empty(m, "a", new int[]{100});
        m.rmdir("a");
        assertEquals(java.util.Set.of("ab/", "ab/4.txt", "keep/", "keep/5.txt", "a.txt"), m.files.keySet());
        try {
            S3ProxyHandler.empty(m, "keep", new int[]{0});
            fail("more than the budget must stop");
        } catch (S3ProxyHandler.Refused expected) {
            assertEquals(409, expected.status);
        }
        assertTrue(m.files.containsKey("keep/5.txt"));
    }

    @Test
    public void namesForFileServersMustBePlain() {
        Store.plainName("reports/2026/a b-c_d.é.csv");
        for (String bad : new String[]{"a\\b", "a\u0000b", "a\nb", "a\u007fb"}) {
            try {
                Store.plainName(bad);
                fail(bad);
            } catch (IllegalArgumentException expected) {
            }
        }
    }

    @Test
    public void aLocalFolderKeepsEverythingInside() throws Exception {
        java.nio.file.Path top = java.nio.file.Files.createTempDirectory("sg-local-").toRealPath();
        java.nio.file.Path shared = java.nio.file.Files.createDirectories(top.resolve("shared")), secret = java.nio.file.Files.createDirectories(top.resolve("secret"));
        java.nio.file.Files.writeString(secret.resolve("keys.txt"), "private");
        LocalStore st = new LocalStore(shared.toString(), "");

        st.write("a/b/hello.txt", "hello world".getBytes(StandardCharsets.UTF_8));          // missing folders are made
        assertEquals("world", new String(st.read("a/b/hello.txt", 6).readAllBytes(), StandardCharsets.UTF_8));
        assertEquals(11, st.stat("a/b/hello.txt").size());
        assertTrue(st.stat("a").dir());
        assertNull(st.stat("nope"));
        assertEquals(java.util.List.of("a"), st.list("").stream().map(Store.Item::name).toList());
        st.rename("a/b/hello.txt", "a/moved.txt");
        try {
            st.rmdir("a");
            fail("a folder with something in it");
        } catch (java.nio.file.DirectoryNotEmptyException expected) {
        }
        st.rmdir("a/b");
        st.delete("a/moved.txt");
        st.rmdir("a");
        assertTrue(st.list("").isEmpty());

        // out through a name
        for (String bad : new String[]{"../secret/keys.txt", "a/../../secret/keys.txt", ".."}) {
            try {
                st.read(bad, 0);
                fail(bad);
            } catch (java.io.IOException expected) {
            }
        }
        // out through links placed inside the folder
        java.nio.file.Files.createSymbolicLink(shared.resolve("link-dir"), secret);
        java.nio.file.Files.createSymbolicLink(shared.resolve("link-file"), secret.resolve("keys.txt"));
        java.nio.file.Files.createSymbolicLink(shared.resolve("inside-link"), shared);
        for (String bad : new String[]{"link-file", "link-dir/keys.txt"}) {
            try {
                st.read(bad, 0).close();
                fail(bad);
            } catch (java.nio.file.AccessDeniedException expected) {
            }
        }
        try {
            st.write("link-dir/planted.txt", new byte[1]);
            fail("writing through a link that leads out");
        } catch (java.nio.file.AccessDeniedException expected) {
        }
        assertFalse(java.nio.file.Files.exists(secret.resolve("planted.txt")));
        assertEquals("links that lead out are not listed", java.util.List.of("inside-link"), st.list("").stream().map(Store.Item::name).toList());

        // a share on a folder of the storage sees only that folder
        st.write("sub/x.txt", new byte[2]);
        LocalStore sub = new LocalStore(shared.toString(), "sub");
        assertEquals(java.util.List.of("x.txt"), sub.list("").stream().map(Store.Item::name).toList());
        try {
            sub.read("../link-file", 0);
            fail("out of the share's folder");
        } catch (java.io.IOException expected) {
        }
    }

    @Test
    public void systemFoldersAndOwnDataAreNotOfferedAsStorage() throws Exception {
        java.nio.file.Path ok = java.nio.file.Files.createTempDirectory("sg-local-ok-");
        assertNull(LocalStore.refuse(ok.toString()));
        assertNotNull(LocalStore.refuse("/"));
        assertNotNull(LocalStore.refuse("/etc"));
        assertNotNull(LocalStore.refuse("relative/folder"));
        assertNotNull(LocalStore.refuse(ok.resolve("missing").toString()));
        java.nio.file.Path file = java.nio.file.Files.writeString(ok.resolve("f.txt"), "x");
        assertNotNull(LocalStore.refuse(file.toString()));
        String data = com.scaleguard.server.licencing.licensing.LicenceUtil.dataDir();
        if (data != null && java.nio.file.Files.isDirectory(java.nio.file.Path.of(data))) {
            assertNotNull("this server's own data", LocalStore.refuse(data));
            assertNotNull("a folder that contains it", LocalStore.refuse(java.nio.file.Path.of(data).toRealPath().getParent().toString()));
        }
    }
}
