package com.scaleguard.server.agents;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.SimpleChannelInboundHandler;
import io.netty.handler.codec.http.FullHttpRequest;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.codec.http.HttpServerCodec;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import org.junit.Test;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.cert.X509Certificate;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** The tunnel over HTTPS, as agents use it: the connection stops being HTTP, stays encrypted, and carries bytes both ways. */
public class AgentTunnelsTest {

    private static String read(InputStream in, int n) throws Exception {
        return new String(in.readNBytes(n), StandardCharsets.UTF_8);
    }

    @Test
    public void anAgentConnectionOverTlsCarriesARequestAndItsAnswer() throws Exception {
        File dir = Files.createTempDirectory("sg-tunnel").toFile(), ks = new File(dir, "k.p12");
        assertEquals(0, new ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-alias", "t", "-keyalg", "RSA", "-keysize", "2048",
                "-dname", "CN=localhost", "-validity", "2", "-storetype", "PKCS12", "-keystore", ks.getPath(), "-storepass", "changeit").inheritIO().start().waitFor());
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(ks)) {
            store.load(in, "changeit".toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(store, "changeit".toCharArray());
        SslContext tls = SslContextBuilder.forServer(kmf).build();

        String backend = AgentTunnels.address("ag_test", "shop", 0);
        AgentTunnels.Tunnel tunnel = AgentTunnels.TUNNELS.get(AgentTunnels.key("ag_test", "shop"));
        EventLoopGroup group = com.scaleguard.server.http.utils.NettyTransport.newGroup(1, "test");
        Channel server = new ServerBootstrap().group(group).channel(com.scaleguard.server.http.utils.NettyTransport.serverChannel())
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast("tls", tls.newHandler(ch.alloc()));
                        ch.pipeline().addLast("http1-codec", new HttpServerCodec());
                        ch.pipeline().addLast("http1-aggregator", new HttpObjectAggregator(65536));
                        ch.pipeline().addLast("frontend", new SimpleChannelInboundHandler<FullHttpRequest>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
                                AgentTunnels.take(ctx, tunnel, false);
                            }
                        });
                    }
                }).bind("127.0.0.1", 0).sync().channel();
        SSLContext trustAll = SSLContext.getInstance("TLS");
        trustAll.init(null, new TrustManager[]{new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) {}
            public void checkServerTrusted(X509Certificate[] c, String a) {}
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, null);
        try (SSLSocket agent = (SSLSocket) trustAll.getSocketFactory().createSocket("127.0.0.1", ((InetSocketAddress) server.localAddress()).getPort())) {
            agent.setSoTimeout(10_000);
            OutputStream out = agent.getOutputStream();
            out.write("POST /agentlink/tunnel?scaleguard=true HTTP/1.1\r\nHost: x\r\nConnection: Upgrade\r\nUpgrade: sg-tunnel\r\nContent-Length: 2\r\n\r\n{}".getBytes(StandardCharsets.UTF_8));
            out.flush();
            StringBuilder head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n")) head.append((char) agent.getInputStream().read());
            assertTrue(head.toString(), head.toString().startsWith("HTTP/1.1 101"));
            for (int i = 0; i < 100 && !AgentTunnels.ready("ag_test", "shop"); i++) Thread.sleep(20);
            assertTrue("the connection waits for a request", AgentTunnels.ready("ag_test", "shop"));

            // what the proxy does: connect to the application's backend address, which is this server's end of the tunnel
            try (Socket proxy = new Socket("127.0.0.1", Integer.parseInt(backend.substring(backend.indexOf(':') + 1)))) {
                proxy.setSoTimeout(10_000);
                proxy.getOutputStream().write("GET / HTTP/1.1\r\n\r\n".getBytes(StandardCharsets.UTF_8));
                assertEquals("GET / HTTP/1.1\r\n\r\n", read(agent.getInputStream(), 18));
                byte[] big = new byte[3_000_000];        // more than the buffers hold: the relay has to pace itself
                new java.util.Random(1).nextBytes(big);
                Thread answer = new Thread(() -> {
                    try {
                        out.write(big);
                        out.flush();
                    } catch (Exception ignored) {
                    }
                });
                answer.start();
                assertEquals(java.util.Arrays.hashCode(big), java.util.Arrays.hashCode(proxy.getInputStream().readNBytes(big.length)));
                answer.join();
            }
            assertEquals("the proxy hung up, so the agent's connection ends too", -1, agent.getInputStream().read());
        } finally {
            server.close();
            AgentTunnels.keep(java.util.Set.of());
            group.shutdownGracefully();
        }
    }

    /** In a cluster: a node that does not keep the agents passes the proxy's connection to the one that does, signed in as a node. */
    @Test
    public void anotherNodePassesItsConnectionsToTheNodeThatHoldsTheAgent() throws Exception {
        AgentTunnels.address("ag_m", "shop", 0);
        AgentTunnels.Tunnel held = AgentTunnels.TUNNELS.get(AgentTunnels.key("ag_m", "shop"));
        EventLoopGroup group = com.scaleguard.server.http.utils.NettyTransport.newGroup(1, "test");
        Channel masterNode = new ServerBootstrap().group(group).channel(com.scaleguard.server.http.utils.NettyTransport.serverChannel())
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast("http1-codec", new HttpServerCodec());
                        ch.pipeline().addLast("http1-aggregator", new HttpObjectAggregator(65536));
                        ch.pipeline().addLast("frontend", new SimpleChannelInboundHandler<FullHttpRequest>() {
                            @Override
                            protected void channelRead0(ChannelHandlerContext ctx, FullHttpRequest req) {
                                if (req.uri().startsWith(AgentTunnels.RELAY)) AgentTunnels.relay(ctx, req);
                                else AgentTunnels.take(ctx, held, false);
                            }
                        });
                    }
                }).bind("127.0.0.1", 0).sync().channel();
        int port = ((InetSocketAddress) masterNode.localAddress()).getPort();
        java.util.function.Supplier<String> before = AgentTunnels.master;
        AgentTunnels.master = () -> "http://127.0.0.1:" + port;
        try (Socket agent = new Socket("127.0.0.1", port)) {
            agent.setSoTimeout(10_000);
            agent.getOutputStream().write("POST /agentlink/tunnel HTTP/1.1\r\nHost: x\r\nContent-Length: 2\r\n\r\n{}".getBytes(StandardCharsets.UTF_8));
            StringBuilder head = new StringBuilder();
            while (!head.toString().endsWith("\r\n\r\n")) head.append((char) agent.getInputStream().read());
            assertTrue(head.toString().startsWith("HTTP/1.1 101"));

            // the other node: its own listener for the same application, in relay mode (its own key here: one JVM plays both nodes)
            AgentTunnels.Tunnel other = AgentTunnels.listen("the other node", "ag_m", "shop", 0, true);
            try (Socket proxy = new Socket("127.0.0.1", other.port)) {
                proxy.setSoTimeout(10_000);
                proxy.getOutputStream().write("ping".getBytes(StandardCharsets.UTF_8));
                assertEquals("ping", read(agent.getInputStream(), 4));
                agent.getOutputStream().write("pong".getBytes(StandardCharsets.UTF_8));
                assertEquals("pong", read(proxy.getInputStream(), 4));
            }
            // without a valid sign-in the master does not take a connection from "a node"
            try (Socket stranger = new Socket("127.0.0.1", port)) {
                stranger.setSoTimeout(10_000);
                stranger.getOutputStream().write(("POST " + AgentTunnels.RELAY + " HTTP/1.1\r\nHost: x\r\nAuthorization: nope\r\nContent-Length: 33\r\n\r\n{\"agentId\":\"ag_m\",\"app\":\"shop\"}  ").getBytes(StandardCharsets.UTF_8));
                assertTrue(read(stranger.getInputStream(), 12).startsWith("HTTP/1.1 401"));
            }
        } finally {
            AgentTunnels.master = before;
            masterNode.close();
            AgentTunnels.keep(java.util.Set.of());
            group.shutdownGracefully();
        }
    }

    @Test
    public void aRedirectToTheApplicationsOwnAddressBecomesThePublicOne() {
        String pub = "https://agent.app.example.com";
        assertEquals(pub + "/api/auth/address?to=%2F", AgentTunnels.publicLocation("http://localhost:3790/api/auth/address?to=%2F", "127.0.0.1:3790", pub));
        assertEquals(pub + "/x", AgentTunnels.publicLocation("http://127.0.0.1:3790/x", "localhost:3790", pub));
        assertEquals(pub, AgentTunnels.publicLocation("http://localhost:3790", "127.0.0.1:3790", pub));
        assertEquals("another port is another program", "http://localhost:37901/x", AgentTunnels.publicLocation("http://localhost:37901/x", "127.0.0.1:3790", pub));
        assertEquals("another site is left alone", "https://accounts.example.org/login", AgentTunnels.publicLocation("https://accounts.example.org/login", "127.0.0.1:3790", pub));
        assertEquals("a path stays a path", "/login", AgentTunnels.publicLocation("/login", "127.0.0.1:3790", pub));
        assertEquals(pub + "/a", AgentTunnels.publicLocation("http://10.0.0.5:8080/a", "10.0.0.5:8080", pub));
    }

    @Test
    public void aTunnelledApplicationGetsTheVisitorsHostNotThisServersPort() throws Exception {
        String backend = AgentTunnels.address("ag_h", "shop", 0), port = backend.substring(backend.indexOf(':') + 1);
        try {
            assertEquals("the visitor's host", "shop.example.com", AgentTunnels.hostFor("127.0.0.1", port, "shop.example.com", "127.0.0.1"));
            assertEquals("no visitor's host known: as before", "127.0.0.1", AgentTunnels.hostFor("127.0.0.1", port, null, "127.0.0.1"));
            assertEquals("any other backend: as before", "10.0.0.5", AgentTunnels.hostFor("10.0.0.5", port, "shop.example.com", "10.0.0.5"));
            assertEquals("a local backend that is no tunnel: as before", "127.0.0.1", AgentTunnels.hostFor("127.0.0.1", "1", "shop.example.com", "127.0.0.1"));
            AgentTunnels.origin("ag_h", "shop", "127.0.0.1:3790", "localhost:3790");
            assertEquals("the one apps.json asks for", "localhost:3790", AgentTunnels.hostFor("127.0.0.1", port, "shop.example.com", "127.0.0.1"));
        } finally {
            AgentTunnels.keep(java.util.Set.of());
        }
    }
}
