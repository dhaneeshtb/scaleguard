package com.scaleguard.server.sites;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

public class SitesTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** The "GET Object" example from Amazon's Signature Version 4 documentation. */
    @Test
    public void s3SignatureMatchesAmazonsExample() {
        S3Client.Config c = new S3Client.Config();
        c.accessKey = "AKIAIOSFODNN7EXAMPLE";
        c.secretKey = "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY";
        String a = S3Client.authorization(c, "GET", "examplebucket.s3.amazonaws.com", "/test.txt",
                Map.of("range", "bytes=0-9", "x-amz-content-sha256", S3Client.EMPTY, "x-amz-date", "20130524T000000Z"), S3Client.EMPTY);
        assertTrue(a, a.endsWith("Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41"));
    }

    private Path zip(String... namesAndText) throws IOException {
        Path f = tmp.newFile().toPath();
        try (ZipOutputStream z = new ZipOutputStream(Files.newOutputStream(f))) {
            for (int i = 0; i < namesAndText.length; i += 2) {
                z.putNextEntry(new ZipEntry(namesAndText[i]));
                z.write(namesAndText[i + 1].getBytes(StandardCharsets.UTF_8));
            }
        }
        return f;
    }

    private static SiteDef site() {
        SiteDef d = new SiteDef();
        d.id = "11111111-2222-3333-4444-555555555555";
        d.name = "shop";
        d.repo = "me/shop";
        return d;
    }

    private static SiteDef.Deploy deploy(String id, String status) {
        SiteDef.Deploy p = new SiteDef.Deploy();
        p.id = id;
        p.status = status;
        return p;
    }

    @Test
    public void publishesOnlyTheChosenFolderAndNeverDotfilesOrEscapes() throws Exception {
        SiteStore store = new SiteStore(tmp.newFolder().toPath());
        SiteDef d = site();
        Path z = zip("shop-abc/README.md", "x", "shop-abc/web/index.html", "home", "shop-abc/web/a/b.css", "css", "shop-abc/web/.env", "SECRET",
                "shop-abc/web/.git/config", "x", "shop-abc/web/../../evil", "x", "shop-abc/website/no.txt", "x");
        assertEquals(Set.of("index.html", "a/b.css"), store.publish(d, "d1", z, true, "web", null).keySet());
        assertEquals(Set.of("index.html", "a/b.css"), store.manifest(d.id, "d1", null).keySet());
        assertThrows(IOException.class, () -> store.publish(d, "d2", z, true, "nope", null));
        assertNull(store.manifest(d.id, "d2", null));
    }

    @Test
    public void pruneKeepsEveryFileAKeptDeployUses() throws Exception {
        SiteStore store = new SiteStore(tmp.newFolder().toPath());
        SiteDef d = site();
        var one = store.publish(d, "d1", zip("index.html", "v1", "same.txt", "same"), false, "", null);
        var two = store.publish(d, "d2", zip("index.html", "v2", "same.txt", "same"), false, "", null);
        d.deploys.add(deploy("d2", "ready"));
        store.prune(d, List.of("d1"), null);
        assertFalse(Files.exists(store.file(d.id, one.get("index.html").hash())));
        assertTrue(Files.exists(store.file(d.id, two.get("index.html").hash())));
        assertTrue(Files.exists(store.file(d.id, two.get("same.txt").hash())));
        assertNotNull(store.manifest(d.id, "d2", null));
        assertNull(store.manifest(d.id, "d1", null));
    }

    @Test
    public void trimKeepsTheLiveDeployHoweverOld() {
        SiteDef d = site();
        for (int i = 0; i < 30; i++) d.deploys.add(deploy("d" + i, i % 2 == 0 ? "ready" : "failed"));
        d.live = "d28";
        List<String> dropped = Sites.trim(d);
        assertFalse(dropped.contains("d28"));
        assertTrue(d.deploys.stream().anyMatch(x -> x.id.equals("d28")));
        assertEquals(Sites.KEEP, d.deploys.stream().filter(x -> x.status.equals("ready")).count());
        assertTrue(dropped.stream().allMatch(x -> Integer.parseInt(x.substring(1)) % 2 == 0));
    }

    @Test
    public void addressesFindTheirPage() {
        Map<String, String> f = Map.of("index.html", "", "about.html", "", "docs/index.html", "", "app.js", "", "404.html", "");
        assertEquals("index.html", SiteHandler.match(f, "", false, true).path());
        assertEquals("about.html", SiteHandler.match(f, "about", false, true).path());
        assertEquals("docs/index.html", SiteHandler.match(f, "docs/", false, true).path());
        assertEquals("/", SiteHandler.match(f, "docs", false, true).redirect());
        assertEquals(404, SiteHandler.match(f, "nope", false, true).status());
        assertEquals("404.html", SiteHandler.match(f, "nope", false, true).path());
        assertEquals("index.html", SiteHandler.match(f, "users/7", true, false).path());
        assertEquals("index.html", SiteHandler.match(f, "users/john.doe", true, true).path());
        assertEquals("a missing script is not answered with a page", 404, SiteHandler.match(f, "old.js", true, false).status());
        assertEquals(404, SiteHandler.match(f, "../../etc/passwd", false, true).status());
    }

    @Test
    public void onlyHashedBuildFilesAreCachedForGood() {
        for (String p : List.of("_next/static/chunks/main.js", "static/js/main.8f3a12bc.js", "assets/index-BxT3k9aQ.js", "static/js/main.8f3a12bc.js.map")) {
            assertTrue(p, SiteHandler.longLived(p, true));
            assertFalse(p, SiteHandler.longLived(p, false));
        }
        for (String p : List.of("index.html", "assets/my-homepage.js", "app.js", "report-20240101.pdf", "assets/report-20240101.pdf")) assertFalse(p, SiteHandler.longLived(p, true));
    }

    @Test
    public void ranges() {
        assertArrayEquals(new long[]{0, 1}, SiteHandler.range("bytes=0-1", 10));
        assertArrayEquals(new long[]{4, 9}, SiteHandler.range("bytes=4-", 10));
        assertArrayEquals(new long[]{7, 9}, SiteHandler.range("bytes=-3", 10));
        assertArrayEquals(new long[]{0, 9}, SiteHandler.range("bytes=0-999", 10));
        long[] out = SiteHandler.range("bytes=10-", 10);
        assertTrue(out[0] > out[1]);
        assertNull(SiteHandler.range("bytes=0-1,3-4", 10));
        assertNull(SiteHandler.range("items=0-1", 10));
    }

    @Test
    public void detectsHowARepositoryIsBuilt() throws Exception {
        assertEquals(false, SiteBuild.detect(Set.of("index.html"), null).get("build"));
        assertEquals("a package.json without a build script is published as it is", false, SiteBuild.detect(Set.of("package.json"), "{\"scripts\":{\"test\":\"x\"}}").get("build"));
        var vite = SiteBuild.detect(Set.of("package-lock.json"), "{\"scripts\":{\"build\":\"vite build\"},\"devDependencies\":{\"vite\":\"7\"}}");
        assertEquals("Vite", vite.get("framework"));
        assertEquals("npm ci", vite.get("installCommand"));
        assertEquals("dist", vite.get("outputDir"));
        assertEquals(true, vite.get("spa"));
        var next = SiteBuild.detect(Set.of("pnpm-lock.yaml"), "{\"scripts\":{\"build\":\"next build\"},\"dependencies\":{\"next\":\"16\"}}");
        assertEquals("pnpm run build", next.get("buildCommand"));
        assertEquals("out", next.get("outputDir"));
    }

    @Test
    public void settingsCantChangeTheWorkflowsStructure() {
        SiteDef d = site();
        d.build = true;
        d.rootDir = "web";
        d.outputDir = "dist";
        d.buildCommand = "npm run build\n      - run: evil";
        assertNull(d.validate());
        String y = SiteBuild.workflow(d);
        assertTrue(y, y.contains("- run: \"npm run build\\n      - run: evil\"\n"));
        assertTrue(y, y.contains("path: \"web/dist\"\n"));
        d.outputDir = "../../etc";
        assertNotNull(d.validate());
    }

    @Test
    public void webhookOnlyWhenGitHubCanReachTheGateway() {
        var pub = GitHubApp.manifest("https://gw.shop.com/adminui/sites", "https://gw.shop.com", "");
        assertTrue(((Map<?, ?>) pub.get("manifest")).containsKey("hook_attributes"));
        var org = GitHubApp.manifest("http://localhost:3000/sites", "http://localhost:8080", "acme");
        assertFalse(((Map<?, ?>) org.get("manifest")).containsKey("hook_attributes"));
        assertTrue(String.valueOf(org.get("action")).endsWith("/organizations/acme/settings/apps/new"));
        assertTrue(String.valueOf(((Map<?, ?>) pub.get("manifest")).get("name")).length() <= 34);
        assertThrows(IllegalArgumentException.class, () -> GitHubApp.manifest("javascript:alert(1)", "https://gw.shop.com", ""));
    }

    @Test
    public void findsTheSiteInsideAnUploadedZip() throws Exception {
        assertEquals("", SiteStore.webRoot(zip("index.html", "x", "a/b.css", "x")));
        assertEquals("shop/dist", SiteStore.webRoot(zip("shop/dist/index.html", "x", "shop/dist/a.js", "x", "__MACOSX/shop/._dist", "x", "shop/.DS_Store", "x")));
        for (Path bad : List.of(zip("a/index.html", "x", "b/index.html", "x"), zip("readme.txt", "x"), zip("a/readme.txt", "x"), zip(".env", "x")))
            assertThrows(IllegalArgumentException.class, () -> SiteStore.webRoot(bad));
        Path text = tmp.newFile().toPath();
        Files.writeString(text, "not a zip");
        assertThrows(IllegalArgumentException.class, () -> SiteStore.webRoot(text));
    }

    @Test
    public void uploadPartsMustFollowEachOther() throws Exception {
        SiteStore store = new SiteStore(tmp.newFolder().toPath());
        String up = "0123456789abcdef0123456789abcdef";
        store.append("s", up, 0, new byte[]{1, 2});
        assertThrows(IllegalArgumentException.class, () -> store.append("s", up, 1, new byte[]{3}));
        assertArrayEquals(new byte[]{1, 2, 3}, Files.readAllBytes(store.append("s", up, 2, new byte[]{3})));
        assertThrows(IllegalArgumentException.class, () -> store.append("s", "../../evil", 0, new byte[]{1}));
    }

    @Test
    public void defaultAddressesAreUnderTheSystemHostname() {
        assertEquals("abcd.x.y.com", SiteRoute.host(" ABCD ", SiteRoute.domain("X.y.com")));
        assertEquals("localhost", SiteRoute.domain("localhost"));
        for (String none : new String[]{null, "", "10.0.0.1", "gateway"}) assertNull(SiteRoute.domain(none));
        for (String bad : List.of("a.b", "-a", "a_b", "", "a".repeat(64))) assertThrows(IllegalArgumentException.class, () -> SiteRoute.host(bad, "x.y.com"));
        assertThrows(IllegalArgumentException.class, () -> SiteRoute.host("a", null));
    }

    @Test
    public void aSiteWithoutARepositoryIsUploadedAndNeverBuilt() {
        SiteDef d = site();
        d.repo = "";
        assertNull(d.validate());
        d.build = true;
        assertNotNull(d.validate());
    }
}
