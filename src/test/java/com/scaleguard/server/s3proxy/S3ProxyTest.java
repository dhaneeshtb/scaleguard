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
}
