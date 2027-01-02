package com.scaleguard.server.http.reverse;

import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.EventLoopGroup;
import io.netty.handler.ssl.SslContext;
import org.junit.Assume;
import org.junit.Test;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.File;
import java.io.FileInputStream;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;

import static org.junit.Assert.assertEquals;

/** The native TLS engine answers with the certificate it was given and offers HTTP/2 only where the name allows it. */
public class ServerTlsTest {

    private static String[] handshake(SslContext tls, String... offered) throws Exception {
        EventLoopGroup group = com.scaleguard.server.http.utils.NettyTransport.newGroup(1, "test");
        Channel server = new ServerBootstrap().group(group).channel(com.scaleguard.server.http.utils.NettyTransport.serverChannel())
                .childHandler(new ChannelInitializer<Channel>() {
                    @Override
                    protected void initChannel(Channel ch) {
                        ch.pipeline().addLast("tls", tls.newHandler(ch.alloc()));
                    }
                }).bind("127.0.0.1", 0).sync().channel();
        SSLContext trustAll = SSLContext.getInstance("TLS");
        trustAll.init(null, new TrustManager[]{new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) {}
            public void checkServerTrusted(X509Certificate[] c, String a) {}
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, null);
        try (SSLSocket client = (SSLSocket) trustAll.getSocketFactory().createSocket("127.0.0.1", ((InetSocketAddress) server.localAddress()).getPort())) {
            client.setSoTimeout(10_000);
            if (offered.length > 0) {
                SSLParameters p = client.getSSLParameters();
                p.setApplicationProtocols(offered);
                client.setSSLParameters(p);
            }
            client.startHandshake();
            return new String[]{client.getApplicationProtocol(), ((X509Certificate) client.getSession().getPeerCertificates()[0]).getSubjectX500Principal().getName()};
        } finally {
            server.close();
            group.shutdownGracefully();
        }
    }

    @Test
    public void http2IsOfferedOnlyWhereItIsAllowed() throws Exception {
        Assume.assumeTrue("no native TLS library for this platform", ServerTls.isNative());
        File dir = Files.createTempDirectory("sg-tls").toFile(), ks = new File(dir, "k.p12");
        assertEquals(0, new ProcessBuilder(System.getProperty("java.home") + "/bin/keytool", "-genkeypair", "-alias", "t", "-keyalg", "EC", "-groupname", "secp256r1",
                "-dname", "CN=shop.example.com", "-validity", "2", "-storetype", "PKCS12", "-keystore", ks.getPath(), "-storepass", "changeit").inheritIO().start().waitFor());
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (FileInputStream in = new FileInputStream(ks)) {
            store.load(in, "changeit".toCharArray());
        }
        PrivateKey key = (PrivateKey) store.getKey("t", "changeit".toCharArray());
        X509Certificate[] chain = {(X509Certificate) store.getCertificate("t")};

        String[] h2 = handshake(ServerTls.build(key, chain, true), "h2", "http/1.1");
        assertEquals("h2", h2[0]);
        assertEquals("CN=shop.example.com", h2[1]);
        assertEquals("a name with HTTP/2 switched off", "http/1.1", handshake(ServerTls.build(key, chain, false), "h2", "http/1.1")[0]);
        assertEquals("an old client that offers nothing is still served", "", handshake(ServerTls.build(key, chain, true))[0]);
        assertEquals("a client that only speaks something else is not refused", "", handshake(ServerTls.build(key, chain, true), "spdy/3")[0]);
    }
}
