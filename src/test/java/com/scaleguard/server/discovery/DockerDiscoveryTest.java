package com.scaleguard.server.discovery;

import com.scaleguard.server.discovery.DockerDiscovery.Service;
import com.scaleguard.utils.JSON;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.*;

public class DockerDiscoveryTest {

    private static String container(String name, String labels, String ports, String ip) {
        return "{\"Id\":\"" + name + "id\",\"Names\":[\"/" + name + "\"],\"Labels\":{" + labels + "},\"Ports\":[" + ports + "],\"NetworkSettings\":{\"Networks\":{\"bridge\":{\"IPAddress\":\"" + ip + "\"}}}}";
    }

    private static final String LIST = "[" + String.join(",",
            container("shop1", "\"scaleguard.host\":\"Shop.Example.com\"", "{\"PrivatePort\":3000,\"PublicPort\":32768,\"Type\":\"tcp\",\"IP\":\"0.0.0.0\"},{\"PrivatePort\":3000,\"PublicPort\":32768,\"Type\":\"tcp\",\"IP\":\"::\"}", "172.17.0.2"),
            container("shop2", "\"scaleguard.host\":\"shop.example.com\"", "{\"PrivatePort\":3000,\"Type\":\"tcp\"}", "172.17.0.3"),
            container("api", "\"scaleguard.host\":\"shop.example.com\",\"scaleguard.path\":\"/api\",\"scaleguard.port\":\"8080\",\"scaleguard.https\":\"true\",\"scaleguard.scheme\":\"https\"",
                    "{\"PrivatePort\":8080,\"Type\":\"tcp\"},{\"PrivatePort\":9090,\"Type\":\"tcp\"},{\"PrivatePort\":53,\"Type\":\"udp\"}", "172.17.0.4"),
            container("two", "\"scaleguard.host\":\"two.example.com\"", "{\"PrivatePort\":80,\"Type\":\"tcp\"},{\"PrivatePort\":443,\"Type\":\"tcp\"}", "172.17.0.5"),
            container("bad", "\"scaleguard.host\":\"not a host; rm -rf\"", "{\"PrivatePort\":80,\"Type\":\"tcp\"}", "172.17.0.6"),
            container("nonet", "\"scaleguard.host\":\"x.example.com\"", "{\"PrivatePort\":80,\"Type\":\"tcp\"}", "")) + "]";

    @Test
    public void labelsBecomeServices() {
        List<String> skipped = new ArrayList<>();
        List<Service> s = DockerDiscovery.parse(JSON.parse(LIST), false, "127.0.0.1", skipped);
        assertEquals(2, s.size());
        Service shop = s.get(0), api = s.get(1);
        assertEquals("shop.example.com", shop.host());
        assertEquals("on the host: the published port where there is one, else the container's own address",
                "[Server[host=127.0.0.1, port=32768, scheme=http], Server[host=172.17.0.3, port=3000, scheme=http]]", shop.servers().toString());
        assertEquals(List.of("shop1", "shop2"), shop.containers());
        assertFalse(shop.https());
        assertEquals("/api", api.path());
        assertTrue(api.https());
        assertEquals("[Server[host=172.17.0.4, port=8080, scheme=https]]", api.servers().toString());
        assertEquals("shop-example-com-api", api.slug());
        assertEquals("several ports and no label; not a host name; no address", 3, skipped.size());
        assertTrue(skipped.toString(), skipped.get(0).startsWith("two: it has several ports"));

        List<Service> inside = DockerDiscovery.parse(JSON.parse(LIST), true, "127.0.0.1", new ArrayList<>());
        assertEquals("inside Docker: always the container's own address", "172.17.0.2", inside.get(0).servers().get(0).host());
        assertEquals("3000", inside.get(0).servers().get(0).port());
    }

    @Test
    public void talksToDockerOverItsUnixSocket() throws Exception {
        java.nio.file.Path sock = java.nio.file.Path.of("/tmp", "sg-docker-" + System.nanoTime() + ".sock");      // a socket path must be short
        StringBuilder asked = new StringBuilder();
        try (var server = java.nio.channels.ServerSocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
            server.bind(java.net.UnixDomainSocketAddress.of(sock));
            Thread t = Thread.ofVirtual().start(() -> {
                try (var c = server.accept()) {
                    java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(4096);
                    c.read(b);
                    asked.append(new String(b.array(), 0, b.position(), java.nio.charset.StandardCharsets.UTF_8));
                    c.write(java.nio.ByteBuffer.wrap("HTTP/1.0 200 OK\r\nContent-Type: application/json\r\n\r\n[{\"Id\":\"x\"}]".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
                } catch (Exception e) {
                    asked.append(e);
                }
            });
            assertEquals("[{\"Id\":\"x\"}]", DockerDiscovery.get("unix://" + sock, "/containers/json"));
            t.join(2000);
            assertTrue(asked.toString(), asked.toString().startsWith("GET /containers/json HTTP/1.0\r\n"));
        } finally {
            java.nio.file.Files.deleteIfExists(sock);
        }
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> DockerDiscovery.get("unix:///tmp/sg-no-such.sock", "/containers/json"));
        assertTrue(e.getMessage(), e.getMessage().startsWith("can't reach Docker"));
    }

    @Test
    public void readsAChunkedAnswer() {
        assertEquals("[{\"a\":1}]", DockerDiscovery.unchunk("5\r\n[{\"a\"\r\n4;x=y\r\n:1}]\r\n0\r\n\r\n"));
    }
}
