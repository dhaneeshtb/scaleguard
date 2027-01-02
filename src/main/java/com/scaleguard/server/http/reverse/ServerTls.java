package com.scaleguard.server.http.reverse;

import com.scaleguard.server.http.h2.ProtocolPipelines;
import com.scaleguard.server.http.router.RouteTable;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.ssl.ApplicationProtocolConfig;
import io.netty.handler.ssl.ApplicationProtocolNames;
import io.netty.handler.ssl.CertificateStore;
import io.netty.handler.ssl.OpenSsl;
import io.netty.handler.ssl.SniHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.SslHandler;
import io.netty.handler.ssl.SslProvider;
import io.netty.util.Mapping;
import io.netty.util.ReferenceCountUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * TLS for the HTTPS listeners through the native library (BoringSSL, netty-tcnative) when there is one for this
 * platform: handshakes cost a fraction of what Java's own TLS takes, which is what a busy HTTPS port spends its time on.
 * The certificate is chosen by the name the client asks for (SNI), from the same {@link CertificateStore} as before; one
 * context is built per certificate and kept until the certificate is replaced (renewal), as for HTTP/3
 * (QuicSniContexts). HTTP/2 is offered per name, like nginx's per-server "http2 on|off".
 *
 * <p>{@code -Dscaleguard.tls.engine=jdk} (or no library for the platform) keeps Java's TLS: {@link SSLServerInitializer}
 * then builds its engine as it always did.
 */
public final class ServerTls {
    private static final Logger LOG = LoggerFactory.getLogger(ServerTls.class);
    static final String DEFAULT_ALIAS = "test1.example.com";    // the same fallback name as ScaleGuardKeyManager
    private static final boolean NATIVE = init();

    private static final Map<CertificateStore.CertificateInfo, SslContext> withH2 = new WeakHashMap<>();
    private static final Map<CertificateStore.CertificateInfo, SslContext> http1Only = new WeakHashMap<>();

    private ServerTls() {}

    /** Call before anything touches TLS: "jdk" switches the native library off for the whole process (backends too). */
    public static void choose() {
        if ("jdk".equalsIgnoreCase(System.getProperty("scaleguard.tls.engine", System.getenv("SCALEGUARD_TLS_ENGINE"))))
            System.setProperty("io.netty.handler.ssl.noOpenSsl", "true");
    }

    private static boolean init() {
        choose();
        boolean ok = false;
        try {
            ok = OpenSsl.isAvailable() && OpenSsl.isAlpnSupported();
        } catch (Throwable t) {
            LOG.debug("Native TLS could not be loaded", t);
        }
        if (ok) LOG.info("TLS engine: native ({})", OpenSsl.versionString());
        else LOG.info("TLS engine: Java ({})", "true".equals(System.getProperty("io.netty.handler.ssl.noOpenSsl")) ? "chosen with scaleguard.tls.engine=jdk"
                : "no native library for this platform: " + (OpenSsl.unavailabilityCause() == null ? "unknown" : OpenSsl.unavailabilityCause().toString()));
        return ok;
    }

    public static boolean isNative() {
        return NATIVE;
    }

    /** The handler that reads the client's first message and continues with the certificate of the name it asks for; null = use Java's TLS. */
    static ChannelHandler handler(int port) {
        return NATIVE ? new BySni(port) : null;
    }

    /** The context for a name, or null when there is no certificate for it nor the fallback one (the handshake then fails, as before). */
    static SslContext context(String sni, int port) {
        CertificateStore.CertificateInfo info = lookup(sni);
        if (info == null) info = lookup(DEFAULT_ALIAS);
        if (info == null || info.getKey() == null || info.getKeyCertChain() == null) return null;
        boolean h2 = ProtocolPipelines.http2Enabled() && (sni == null || RouteTable.getInstance().http2Allowed(sni, port));
        Map<CertificateStore.CertificateInfo, SslContext> cache = h2 ? withH2 : http1Only;
        synchronized (cache) {
            SslContext ctx = cache.get(info);
            if (ctx == null) {
                try {
                    ctx = build(info.getKey(), info.getKeyCertChain(), h2);
                } catch (Exception e) {
                    LOG.warn("No TLS context for '{}': {}", sni, e.toString());
                    return null;
                }
                cache.put(info, ctx);
            }
            return ctx;
        }
    }

    static SslContext build(java.security.PrivateKey key, java.security.cert.X509Certificate[] chain, boolean h2) throws Exception {
        SslContextBuilder b = SslContextBuilder.forServer(key, chain).sslProvider(SslProvider.OPENSSL);
        if (ProtocolPipelines.http2Enabled()) {
            String[] offered = h2 ? new String[]{ApplicationProtocolNames.HTTP_2, ApplicationProtocolNames.HTTP_1_1} : new String[]{ApplicationProtocolNames.HTTP_1_1};
            // a client that offers none of these continues without one, and is spoken to in HTTP/1.1
            b.applicationProtocolConfig(new ApplicationProtocolConfig(ApplicationProtocolConfig.Protocol.ALPN,
                    ApplicationProtocolConfig.SelectorFailureBehavior.NO_ADVERTISE, ApplicationProtocolConfig.SelectedListenerFailureBehavior.ACCEPT, offered));
        }
        return b.build();
    }

    private static CertificateStore.CertificateInfo lookup(String name) {
        if (name == null || name.isBlank()) return null;
        try {
            return CertificateStore.get(name.toLowerCase(Locale.ROOT));
        } catch (Exception e) {
            return null;
        }
    }

    /** Becomes the connection's SslHandler, under the same name ("tls"), once the client has said which name it wants. */
    private static final class BySni extends SniHandler {
        BySni(int port) {
            super((Mapping<String, SslContext>) name -> context(name, port));
        }

        @Override
        protected void replaceHandler(ChannelHandlerContext ctx, String hostname, SslContext sslContext) throws Exception {
            if (sslContext == null) {       // no certificate to answer with
                ctx.close();
                return;
            }
            SslHandler tls = null;
            try {
                tls = newSslHandler(sslContext, ctx.alloc());
                ctx.pipeline().replace(this, SSLServerInitializer.TLS, tls);
                tls = null;
            } finally {
                if (tls != null) ReferenceCountUtil.safeRelease(tls.engine());
            }
        }
    }
}
