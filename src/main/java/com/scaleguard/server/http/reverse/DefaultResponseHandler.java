package com.scaleguard.server.http.reverse;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.http.auth.AuthUtils;
import com.scaleguard.server.http.cache.CacheManagers;
import com.scaleguard.server.http.cache.DuckDBCacheManager;
import com.scaleguard.server.http.metrics.MetricsHandler;
import com.scaleguard.server.http.router.*;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.http.*;
import io.netty.util.CharsetUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Collection;
import java.util.List;
import java.util.stream.Collectors;

public class DefaultResponseHandler {

    /** -Dscaleguard.adminui=false: don't serve the admin UI; /adminui is answered like any unrouted path. The admin API
     *  stays on (the cluster and scripts use it). On by default. */
    static boolean adminUiEnabled() {
        return !"false".equalsIgnoreCase(com.scaleguard.server.http.utils.AppProperties.get("scaleguard.adminui").trim());
    }

    private static final Logger logger = LoggerFactory.getLogger(DefaultResponseHandler.class);

    /** Shared singleton — DefaultResponseHandler has no per-instance mutable state. */
    private static final DefaultResponseHandler INSTANCE = new DefaultResponseHandler();

    /** Return the shared singleton to avoid per-request allocation. */
    public static DefaultResponseHandler getInstance() {
        return INSTANCE;
    }

    private static String version = null;

    private static  HttpStaticFileServerHandler fileserveHandler = new HttpStaticFileServerHandler();

    private String parseJosnRequest(FullHttpRequest request) {
        ByteBuf jsonBuf = request.content();
        String jsonStr = jsonBuf.toString(CharsetUtil.UTF_8);
        return jsonStr;
    }

    /** Answers requests no route matched. Returns true when nothing here served it either (the welcome fallback). */
    /** The status a request with no route and no built-in endpoint gets: 200 for "/" (load balancer checks), else 403. */
    public static int unroutedStatus(Object msg) {
        if (!(msg instanceof HttpRequest r)) return 403;
        String path = r.uri().split("\\?", 2)[0];
        return path.isEmpty() || path.equals("/") ? 200 : 403;
    }

    public boolean handle(final ChannelHandlerContext ctx, SourceSystem sourceSystem, Object msg) {
        if (msg instanceof HttpRequest) {
            HttpRequest request = (HttpRequest) msg;

            if (request.method().name().equalsIgnoreCase("options")) {
                handleSuccess(ctx,"{}");
                return false;

            }
            String body =null;
            if (request.method().name().equalsIgnoreCase("post")) {
                body = parseJosnRequest((FullHttpRequest) request);
            }
            String uris[]=request.uri().split("\\?");
            String uri =uris[0];
            String params[] =uri.split("/");

            String token = request.headers().get("Authorization");
            boolean isValidToken = AuthUtils.isTokenValid(token);

            if (com.scaleguard.server.security.oauth.OAuthServer.handles(uri)) {
                // OAuth 2.0 token service: public endpoints, the client authenticates itself
                String reqBody = request instanceof FullHttpRequest fr && body == null
                        ? fr.content().toString(CharsetUtil.UTF_8) : body;
                handleResponse(ctx, com.scaleguard.server.security.oauth.OAuthServer.handle(request.method().name(),
                        request.uri(), request.headers(), reqBody,
                        com.scaleguard.server.http.h2.ProtocolPipelines.isTls(ctx.channel())));
                return false;
            }
            if (uri.equals(com.scaleguard.server.agents.AgentTunnels.PATH) && request instanceof FullHttpRequest fr) {
                // a control agent offers a connection to reach its application through: signed, then no longer HTTP
                com.scaleguard.server.agents.AgentTunnels.upgrade(ctx, fr);
                return false;
            }
            if (uri.equals(com.scaleguard.server.agents.AgentTunnels.RELAY) && request instanceof FullHttpRequest fr) {
                // another node of the cluster hands over a connection for a tunnelled application (signed in as a node)
                com.scaleguard.server.agents.AgentTunnels.relay(ctx, fr);
                return false;
            }
            if (uri.equals(com.scaleguard.server.sites.SiteRoute.WEBHOOK) && request instanceof FullHttpRequest fr) {
                // GitHub's push notice: public, authenticated by its signature over the raw body
                handleResponse(ctx, com.scaleguard.server.sites.SiteRoute.webhook(io.netty.buffer.ByteBufUtil.getBytes(fr.content()),
                        request.headers().get("X-Hub-Signature-256")));
                return false;
            }
            if(uri.startsWith("/adminui") && adminUiEnabled()){

                String fileDefault = null;

                if(!params[params.length-1].contains(".")){
                    fileDefault = "adminui/index.html";
                }
                try {
                    fileserveHandler.channelRead0(ctx, (FullHttpRequest) msg,fileDefault);

                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
                return false;

            }else if (uri.equals("/healthz")) {
                handleHealthz(ctx);
                return false;
            } else if (uri.startsWith("/health")) {
                handleHealth(ctx, sourceSystem);
                return false;
            } else if (uri.equals("/metrics")) {
                handleMetrics(ctx);
                return false;
            } else if (uri.startsWith("/info")) {
                handleInfo(ctx, sourceSystem);
                return false;
            } else if (uri.startsWith("/stats")) {
                handleStats(ctx, sourceSystem);
                return false;
            }  else if (uri.startsWith("/config")) {
                if(!isValidToken){
                    handleFailure(ctx,"no valid auth token",HttpResponseStatus.FORBIDDEN);
                    return false;
                }
                String type = null;
                if (uri.contains("sourcesystems")) {
                    type = "sourcesystems";
                } else if (uri.contains("targetsystems")) {
                    type = "targetsystems";
                } else if (uri.contains("hostgroups")) {
                    type = "hostgroups";
                }else if (uri.contains("renewcert")) {
                    type = "renewcert";
                }else if (uri.contains("quickmapping")) {
                    type = "quickmapping";
                }

                RequestRoutingResponse onMaster = com.scaleguard.server.cluster.MasterRouter.route(request.method().name(), uri,
                        request.uri(), body, request.headers().get("X-ScaleGuard-Forwarded-By"));
                if (onMaster != null) {
                    handleResponse(ctx, onMaster);
                    return false;
                }
                com.fasterxml.jackson.databind.JsonNode saved = null;
                if (request.method().name().equalsIgnoreCase("post")||request.method().name().equalsIgnoreCase("delete")) {
                    try {
                        saved = ConfigManager.update(type,request.method().name(),params, body);
                    } catch (Exception e) {
                        handleFailure(ctx, e.getMessage());
                        return false;
                    }

                } else {
                    handleConfig(ctx,type,params);
                    return false;
                }
                // Return the saved record (with its generated id) so API clients don't have to re-list to find it.
                handleSuccess(ctx, saved != null ? saved.toString() : "{}");
                return false;
            }else {

                if(params.length>1 && RequestRoutingContexts.routesMap.containsKey(params[1])){


                    RequestRoute rr = RequestRoutingContexts.routesMap.get(params[1]);
                    if(rr.isAuthNeeded() && !isValidToken){
                        handleFailure(ctx, "no valid auth token", HttpResponseStatus.FORBIDDEN);
                        return false;
                    }

                    if (isValidToken) {
                        RequestRoutingResponse onMaster = com.scaleguard.server.cluster.MasterRouter.route(request.method().name(), uri,
                                request.uri(), body, request.headers().get("X-ScaleGuard-Forwarded-By"));
                        if (onMaster != null) {
                            handleResponse(ctx, onMaster);
                            return false;
                        }
                    }
                    boolean signIn = rr instanceof com.scaleguard.server.login.LoginRoute && "post".equalsIgnoreCase(request.method().name());
                    try {
                      RequestRoutingResponse resp =   rr.handle(request.method().name(), rr.receivesQueryString() ? request.uri() : uri, body,
                              new RequestRoute.Caller(isValidToken ? AuthUtils.getAuthInfo(token).getUserName() : null, clientIp(ctx, request)));
                      if (signIn) auditSignIn(ctx, request, body, null);
                      handleResponse(ctx,resp);
                      return false;
                    }catch (Exception e){
                        if (signIn) auditSignIn(ctx, request, body, e);
                        handleFailure(ctx, e.getMessage(), failureStatus(e));
                        return false;
                    }
                }
            }
        }

        // No route and no built-in endpoint: refuse it (a 200 told scanners probing /.env or /.aws/credentials that
        // something answered). "/" keeps its 200: load balancers and probes check it by default.
        boolean root = unroutedStatus(msg) == 200;
        ByteBuf content = Unpooled.copiedBuffer(root ? "Welcome to Scaleguard!" : "Forbidden", CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1,
                root ? HttpResponseStatus.OK : HttpResponseStatus.FORBIDDEN, content);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, root ? "text/html" : "text/plain; charset=utf-8");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        ctx.writeAndFlush(response).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) throws Exception {
                //It is successful here, and does not represent the success of the customer, and brush out the data success default representative has completed
                if (future.isSuccess()) {
                    ctx.channel().read();
                } else {
                    future.channel().close();
                }
            }
        });
        return true;
    }

    private static String clientIp(ChannelHandlerContext ctx, HttpRequest request) {
        java.net.InetSocketAddress peer = com.scaleguard.server.http.h3.Http3Listener.peer(ctx.channel());
        return ClientIpResolver.resolve(peer != null && peer.getAddress() != null ? peer.getAddress().getHostAddress() : "unknown",
                request.headers().get("X-Forwarded-For"));
    }

    /** A wrong user name or password is the caller's mistake: 401. Any other failure of an admin route is a 500. */
    static HttpResponseStatus failureStatus(Exception e) {
        return e instanceof AuthUtils.InvalidCredentialsException ? HttpResponseStatus.UNAUTHORIZED : HttpResponseStatus.INTERNAL_SERVER_ERROR;
    }

    /** Records an admin console sign-in attempt (never the password) in the audit history. */
    private static void auditSignIn(ChannelHandlerContext ctx, HttpRequest request, String body, Exception failure) {
        try {
            String ip = clientIp(ctx, request);
            JsonNode n = null;
            try {
                n = body == null ? null : new com.fasterxml.jackson.databind.ObjectMapper().readTree(body);
            } catch (Exception ignored) {
            }
            String user = n == null ? null : n.path("username").asText(null);
            String reason = null;
            if (failure != null) {
                reason = user == null || n.path("password").isMissingNode() ? "Malformed sign-in request"
                        : AuthUtils.isAdminUser(user) ? "Wrong password" : "Unknown user name";
            }
            com.scaleguard.server.security.AdminAudit.signIn(user, failure == null, reason, ip,
                    request.headers().get(HttpHeaderNames.USER_AGENT));
        } catch (Exception e) {
            logger.debug("Admin audit skipped: {}", e.toString());
        }
    }

    public void handleHealth(final ChannelHandlerContext ctx, SourceSystem sourceSystem) {
        ByteBuf content = Unpooled.copiedBuffer("{\"status\":\"healthy\"}", CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, content);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");

        ctx.writeAndFlush(response).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) throws Exception {
                if (future.isSuccess()) {
                    ctx.channel().read();
                } else {
                    future.channel().close();
                }
            }
        });
    }

    public void handleHealthz(final ChannelHandlerContext ctx) {
        ObjectNode health = LocalSystemLoader.mapper.createObjectNode();

        // Server info
        Runtime runtime = Runtime.getRuntime();
        long uptimeMs = java.lang.management.ManagementFactory.getRuntimeMXBean().getUptime();
        health.put("uptime_seconds", uptimeMs / 1000);

        // Route counts
        ObjectNode routes = LocalSystemLoader.mapper.createObjectNode();
        routes.put("sources", RouteTable.getInstance().getSourceSystsems().size());
        routes.put("targets", RouteTable.getInstance().getTargetSystems().size());
        routes.put("hostGroups", RouteTable.getInstance().getHostGroups().size());
        health.set("routes", routes);

        // Host health
        long totalHosts = RouteTable.getInstance().getHostGroups().size();
        long reachableHosts = RouteTable.getInstance().getHostGroups().stream()
                .filter(HostGroup::isReachable).count();
        ObjectNode hosts = LocalSystemLoader.mapper.createObjectNode();
        hosts.put("total", totalHosts);
        hosts.put("reachable", reachableHosts);
        hosts.put("unreachable", totalHosts - reachableHosts);
        health.set("hosts", hosts);

        // Memory
        ObjectNode memory = LocalSystemLoader.mapper.createObjectNode();
        memory.put("used_bytes", runtime.totalMemory() - runtime.freeMemory());
        memory.put("max_bytes", runtime.maxMemory());
        memory.put("total_bytes", runtime.totalMemory());
        health.set("memory", memory);

        // Protocols
        ObjectNode protocols = LocalSystemLoader.mapper.createObjectNode();
        protocols.put("http2", com.scaleguard.server.http.h2.ProtocolPipelines.http2Enabled());
        ObjectNode h3 = LocalSystemLoader.mapper.createObjectNode();
        h3.put("enabled", com.scaleguard.server.http.h3.Http3Listener.enabled());
        com.fasterxml.jackson.databind.node.ArrayNode h3ports = h3.putArray("udpPorts");
        com.scaleguard.server.http.h3.Http3Listener.ports().stream().sorted().forEach(h3ports::add);
        if (com.scaleguard.server.http.h3.Http3Listener.unavailableReason() != null) {
            h3.put("unavailable", com.scaleguard.server.http.h3.Http3Listener.unavailableReason());
        }
        protocols.set("http3", h3);
        health.set("protocols", protocols);

        // Cache stats (DuckDB if active, otherwise in-memory note)
        try {
            if (CacheManagers.get() instanceof DuckDBCacheManager) {
                health.put("cache", ((DuckDBCacheManager) CacheManagers.get()).stats());
            } else {
                health.put("cache", "in-memory");
            }
        } catch (Exception ignored) {
            health.put("cache", "unavailable");
        }

        // Overall status: unhealthy if we have host groups configured but none reachable
        boolean isHealthy = totalHosts == 0 || reachableHosts > 0;
        health.put("status", isHealthy ? "healthy" : "unhealthy");

        HttpResponseStatus status = isHealthy ? HttpResponseStatus.OK : HttpResponseStatus.SERVICE_UNAVAILABLE;
        ByteBuf content;
        try {
            content = Unpooled.copiedBuffer(LocalSystemLoader.mapper.writerWithDefaultPrettyPrinter()
                    .writeValueAsString(health), CharsetUtil.UTF_8);
        } catch (JsonProcessingException e) {
            content = Unpooled.copiedBuffer("{\"status\":\"error\"}", CharsetUtil.UTF_8);
            status = HttpResponseStatus.INTERNAL_SERVER_ERROR;
        }
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, content);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
        ctx.writeAndFlush(response).addListener(future -> {
            if (future.isSuccess()) {
                ctx.channel().read();
            } else {
                ((ChannelFuture) future).channel().close();
            }
        });
    }

    public void handleMetrics(final ChannelHandlerContext ctx) {
        String metricsText = MetricsHandler.generateMetrics();
        ByteBuf content = Unpooled.copiedBuffer(metricsText, CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, content);
        // Prometheus expects text/plain with version parameter
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "text/plain; version=0.0.4; charset=utf-8");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
        ctx.writeAndFlush(response).addListener(future -> {
            if (future.isSuccess()) {
                ctx.channel().read();
            } else {
                ((ChannelFuture) future).channel().close();
            }
        });
    }

    public void handleStats(final ChannelHandlerContext ctx, SourceSystem sourceSystem) {
        ByteBuf content = Unpooled.copiedBuffer(RouteLogger.toStatsJson().toString(), CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, content);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");

        ctx.writeAndFlush(response).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) throws Exception {
                //It is successful here, and does not represent the success of the customer, and brush out the data success default representative has completed
                if (future.isSuccess()) {
                    ctx.channel().read();
                } else {
                    future.channel().close();
                }
            }
        });
    }

    private String getId(String type,String[] params){
        String potentialId =params!=null? params[params.length-1]:null;
        if(type!=null && !type.equalsIgnoreCase(potentialId)){
            return potentialId;
        }
        return null;
    }

    /** Adds each host's live health ("reachable": health check passing and not ejected) to its JSON; it isn't stored, so it isn't serialised. */
    private static void withHealth(JsonNode json, List<HostGroup> hosts) {
        if (json == null || !json.isArray() || hosts == null) return;
        for (int i = 0; i < hosts.size() && i < json.size(); i++) {
            if (json.get(i) instanceof ObjectNode o) o.put("reachable", hosts.get(i).isReachable());
        }
    }

    public void handleConfig(final ChannelHandlerContext ctx,String type,String params[]) {
        ObjectNode finalObject = LocalSystemLoader.mapper.createObjectNode();
        if(type==null||"sourcesystems".equalsIgnoreCase(type)) {
            List<SourceSystem> ss =  RouteTable.getInstance().getSourceSystsems();
            String id = getId(type,params);
            if(id!=null){
                ss = ss.stream().filter(s->s.getId().equalsIgnoreCase(id)).collect(Collectors.toList());
            }
            JsonNode sourceSystems = LocalSystemLoader.mapper.valueToTree(ss);
            finalObject.set("sourcesystems", sourceSystems);
        }else if("targetsystems".equalsIgnoreCase(type)) {
            Collection<TargetSystem> ss =   RouteTable.getInstance().getTargetSystems().values();
            String id = getId(type,params);
            if(id!=null){
                ss = ss.stream().filter(s->s.getId().equalsIgnoreCase(id)).collect(Collectors.toList());
            }
            JsonNode sourceSystems = LocalSystemLoader.mapper.valueToTree(ss);
            int i = 0;
            for (TargetSystem t : ss) withHealth(sourceSystems.get(i++).get("hostGroups"), t.getHostGroups());
            finalObject.set("targetsystems", sourceSystems);
        }else if("hostgroups".equalsIgnoreCase(type)) {
            List<HostGroup> ss =   RouteTable.getInstance().getHostGroups();
            String id = getId(type,params);
            if(id!=null){
                ss = ss.stream().filter(s->s.getId().equalsIgnoreCase(id)).collect(Collectors.toList());
            }
            JsonNode sourceSystems = LocalSystemLoader.mapper.valueToTree(ss);
            withHealth(sourceSystems, ss);
            finalObject.set("hostgroups", sourceSystems);
        }
        ByteBuf content;
        try {
            content = Unpooled.copiedBuffer(LocalSystemLoader.mapper.writerWithDefaultPrettyPrinter().writeValueAsString(finalObject), CharsetUtil.UTF_8);
        } catch (JsonProcessingException e) {
            logger.error("Failed to serialise config response: {}", e.getMessage(), e);
            handleFailure(ctx, "failed to serialise config");
            return;
        }
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, content);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");

        //content.release();
        ctx.writeAndFlush(response).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) throws Exception {
                //It is successful here, and does not represent the success of the customer, and brush out the data success default representative has completed
                if (future.isSuccess()) {
                    ctx.channel().read();
                } else {
                    future.channel().close();
                }
            }
        });
    }

    public void handleResponse(final ChannelHandlerContext ctx, RequestRoutingResponse resp) {
        if (resp.getDeferred() != null) {
            // finished off the I/O thread; write the result back on the channel's event loop
            resp.getDeferred().whenComplete((r, e) -> ctx.executor().execute(() -> handleResponse(ctx,
                    r != null ? r : new RequestRoutingResponse(500, "{\"message\":\"internal error\"}"))));
            return;
        }
        ByteBuf content = resp.getBytes() != null ? Unpooled.wrappedBuffer(resp.getBytes())
                : Unpooled.copiedBuffer(resp.getBody() != null ? resp.getBody() : "", CharsetUtil.UTF_8);
        HttpResponseStatus status = HttpResponseStatus.valueOf(resp.getStatus());
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, status, content);
        String contentType = resp.getContentType() != null ? resp.getContentType() : "application/json";
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, contentType);
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_HEADERS, "*");
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_METHODS, "*");
        response.headers().set("Access-Control-Allow-Private-Network", "true");
        if (resp.getHeaders() != null) resp.getHeaders().forEach((k, v) -> response.headers().set(k, v));

        ctx.writeAndFlush(response).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) throws Exception {
                if (future.isSuccess()) {
                    ctx.channel().read();
                } else {
                    future.channel().close();
                }
            }
        });
    }

    public void handleSuccess(final ChannelHandlerContext ctx, String message) {
        ByteBuf content = Unpooled.copiedBuffer(message, CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, content);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_HEADERS, "*");
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_METHODS, "*");
        response.headers().set("Access-Control-Allow-Private-Network", "true");


        ByteBuf finalContent = content;
        ctx.writeAndFlush(response).addListener((ChannelFutureListener) future -> {
            if (future.isSuccess()) {
                ctx.channel().read();
            } else {
                future.channel().close();
            }
        });
    }

    public void handleFailure(final ChannelHandlerContext ctx, String message) {
        handleFailure(ctx,message,HttpResponseStatus.INTERNAL_SERVER_ERROR);
    }
    public void handleFailure(final ChannelHandlerContext ctx, String message, HttpResponseStatus code) {
        handleFailure(ctx, message, code, java.util.Map.of());
    }

    public void handleFailure(final ChannelHandlerContext ctx, String message, HttpResponseStatus code, java.util.Map<String, String> extraHeaders) {
        // a person opening the address in a browser gets a page; every program gets the JSON it always got
        ScaleGuardFrontendHandler front = ErrorPage.ON && code.code() >= 400 ? ctx.pipeline().get(ScaleGuardFrontendHandler.class) : null;
        boolean page = front != null && front.wantsPage();
        // Escape the message so quotes or newlines in exception text can't produce invalid JSON.
        String safe = new String(com.fasterxml.jackson.core.io.JsonStringEncoder.getInstance().quoteAsString(message == null ? "" : message));
        String reference = extraHeaders.getOrDefault("X-ScaleGuard-Incident", extraHeaders.getOrDefault("X-Trace-Id", ""));
        ByteBuf content = Unpooled.copiedBuffer(page ? ErrorPage.html(code.code(), reference) : "{\"message\":\"" + safe + "\"}", CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, code, content);
        extraHeaders.forEach((k, v) -> response.headers().set(k, v));
        if (page) response.headers().set(HttpHeaderNames.CACHE_CONTROL, "no-store");
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, page ? "text/html; charset=utf-8" : "application/json");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        response.headers().set(HttpHeaderNames.ACCESS_CONTROL_ALLOW_ORIGIN, "*");
        ctx.writeAndFlush(response).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) throws Exception {
                //It is successful here, and does not represent the success of the customer, and brush out the data success default representative has completed
                if (future.isSuccess()) {
                    ctx.channel().read();
                } else {
                    future.channel().close();
                }
            }
        });
    }

    public void handleInfo(final ChannelHandlerContext ctx, SourceSystem sourceSystem) {
        if (version == null) {
            String content = "{}";
            try {
                content = Files.lines(Paths.get("version.json"))
                        .collect(Collectors.joining(System.lineSeparator()));
            } catch (IOException e) {
                logger.warn("Could not read version.json, returning empty info: {}", e.getMessage());
            }
            version = content;
        }
        ByteBuf content = Unpooled.copiedBuffer(version, CharsetUtil.UTF_8);
        FullHttpResponse response = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK, content);
        response.headers().set(HttpHeaderNames.CONTENT_TYPE, "application/json");
        response.headers().set(HttpHeaderNames.CONTENT_LENGTH, content.readableBytes());
        ctx.writeAndFlush(response).addListener(new ChannelFutureListener() {
            @Override
            public void operationComplete(ChannelFuture future) throws Exception {
                //It is successful here, and does not represent the success of the customer, and brush out the data success default representative has completed
                if (future.isSuccess()) {
                    ctx.channel().read();
                } else {
                    future.channel().close();
                }
            }
        });
    }
}
