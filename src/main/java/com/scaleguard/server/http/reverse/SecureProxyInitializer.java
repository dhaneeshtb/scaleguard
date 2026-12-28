package com.scaleguard.server.http.reverse;

import com.scaleguard.server.http.router.RouteTarget;
import io.netty.channel.Channel;
import io.netty.channel.ChannelInitializer;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.socket.SocketChannel;
import io.netty.handler.codec.http.HttpClientCodec;
import io.netty.handler.codec.http.HttpObjectAggregator;
import io.netty.handler.logging.LogLevel;
import io.netty.handler.logging.LoggingHandler;
import io.netty.handler.ssl.SslContext;
import io.netty.handler.ssl.SslContextBuilder;
import io.netty.handler.ssl.util.InsecureTrustManagerFactory;

import javax.net.ssl.SSLException;

public class SecureProxyInitializer extends ChannelInitializer<SocketChannel> {

	private String cacheKey;
	private Channel inbound;
	private final boolean isSecureBackend;
	static SslContext sslContext=null;

	RouteTarget rt;
	static{
		try {
			sslContext= SslContextBuilder.forClient().trustManager(InsecureTrustManagerFactory.INSTANCE).build();
		} catch (SSLException e) {
			throw new RuntimeException(e);
		}

	}



	public SecureProxyInitializer(RouteTarget rt, Channel inbound, boolean isSecureBackend,String cacheKey){
		this.inbound = inbound;
		this.isSecureBackend = isSecureBackend;
		this.cacheKey=cacheKey;
		this.rt=rt;
	}


	/** -Dscaleguard.streamResponses=false restores whole-response buffering (the old behaviour). */
	static final boolean STREAM_RESPONSES = !"false".equalsIgnoreCase(System.getProperty("scaleguard.streamResponses"));

	private static final io.netty.handler.codec.http.HttpDecoderConfig BACKEND_DECODER = new io.netty.handler.codec.http.HttpDecoderConfig()
			.setMaxHeaderSize(Integer.getInteger("scaleguard.maxBackendHeaderBytes", 16 * 1024))
			.setMaxChunkSize(64 * 1024)   // fewer, larger body pieces when streaming
			.setValidateHeaders(Boolean.getBoolean("scaleguard.validateBackendHeaders"));

	static boolean needsWholeResponse(RouteTarget rt, String cacheKey) {
		return cacheKey != null || (rt != null && (rt.getLastGoodKey() != null || com.scaleguard.server.analytics.TrafficMirror.hasWaiting(rt.getTargetSystem())))
				|| !STREAM_RESPONSES;
	}

	@Override
	public void initChannel(SocketChannel ch) throws Exception {
		ChannelPipeline pipeline = ch.pipeline();

		// Add SSL handler first to encrypt and decrypt everything.
		// In this example, we use a bogus certificate in the server side
		// and accept any invalid certificates in the client side.
		// You will need something more complicated to identify both
		// and server in the real world.

		// (no LoggingHandler: even with logging off it is an extra hop for every read, write and flush)
		if (isSecureBackend) {
			// SNI + optional certificate verification per target (nginx proxy_ssl_server_name / proxy_ssl_verify)
			com.scaleguard.server.http.router.TargetSystem t = rt != null ? rt.getTargetSystem() : null;
			com.scaleguard.server.http.router.HostGroup hg = rt != null ? rt.getSelectedHost() : null;
			String host = hg != null ? hg.getHost() : t != null ? t.getHost() : null;
			int port = 443;
			try { port = Integer.parseInt(hg != null ? hg.getPort() : t.getPort()); } catch (Exception ignored) { }
			pipeline.addLast(host != null ? UpstreamTls.http1(t, ch.alloc(), host, port) : sslContext.newHandler(ch.alloc()));
		}
		// Match the inbound cap so large backend responses are also bounded.
		// Default 10 MB; tune via -Dscaleguard.maxBodyBytes.
		int maxBody = Integer.getInteger("scaleguard.maxBodyBytes", 10 * 1024 * 1024);
		// Backend responses are parsed line by line (no CR/LF injection possible); skipping the per-character header
		// validation saves measurable CPU per request. -Dscaleguard.validateBackendHeaders=true turns it back on.
		pipeline.addLast(new HttpClientCodec(BACKEND_DECODER, false, false));
		// Responses are streamed to the client as they arrive; only routes that cache responses need them whole.
		// (and targets with sync / strict mirrors, whose answers are held until the backup has answered)
		if (needsWholeResponse(rt, cacheKey)) pipeline.addLast(new HttpObjectAggregator(maxBody));
		// proxy_read_timeout: 504 when a backend that owes a response goes quiet
		long readTimeout = rt != null && rt.getTargetSystem() != null ? rt.getTargetSystem().readTimeoutMillis()
				: Integer.getInteger("scaleguard.readTimeoutSeconds", 60) * 1000L;
		pipeline.addLast("response-timeout", new ResponseTimeoutHandler(readTimeout));
		pipeline.addLast(new ScaleGuardBackendHandler(rt,inbound,cacheKey));
	}
}