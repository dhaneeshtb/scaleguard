package com.scaleguard.server.http.reverse;

import com.scaleguard.server.acmechallengeroute.AcmeChannelgeRoute;
import com.scaleguard.server.application.AppRoute;
import com.scaleguard.server.application.ClientRoute;
import com.scaleguard.server.asyncengines.AsyncEngineRoute;
import com.scaleguard.server.asyncengines.QueueEventRoute;
import com.scaleguard.server.certificates.CertificatesRoute;
import com.scaleguard.server.dns.DNSRoute;
import com.scaleguard.server.dns.TunnelRoute;
import com.scaleguard.server.login.LoginRoute;
import com.scaleguard.server.registration.RegisterRoute;
import com.scaleguard.server.security.RateLimitRoute;
import com.scaleguard.server.security.waf.WafRoute;
import com.scaleguard.server.system.SystemsRoute;

import java.util.HashMap;
import java.util.Map;

public class RequestRoutingContexts {

    private RequestRoutingContexts(){}

    public static final Map<String,RequestRoute> routesMap=new HashMap<>();

    static {
        routesMap.put("certificates",new CertificatesRoute());
        routesMap.put("systems",new SystemsRoute());
        routesMap.put("signin",new LoginRoute());
        routesMap.put("dns",new DNSRoute());
        routesMap.put("tunnel",new TunnelRoute());
        routesMap.put("asyncengines",new AsyncEngineRoute());
        routesMap.put("queueevents",new QueueEventRoute());

        routesMap.put("register",new RegisterRoute());
        routesMap.put("apps",new AppRoute());
        routesMap.put("clients",new ClientRoute());
        routesMap.put("oauth",new com.scaleguard.server.security.oauth.OAuthRoute());
        routesMap.put(".well-known",new AcmeChannelgeRoute());
        routesMap.put("ratelimit",new RateLimitRoute());
        routesMap.put("waf",new WafRoute());
        routesMap.put("backends",new com.scaleguard.server.http.router.BackendHealthRoute());
        routesMap.put("analytics",new com.scaleguard.server.analytics.AnalyticsRoute());
        routesMap.put("traffic",new com.scaleguard.server.analytics.TrafficRoute());
        routesMap.put("functions",new com.scaleguard.server.functions.FunctionRoute());
        routesMap.put("sites",new com.scaleguard.server.sites.SiteRoute());
        routesMap.put("s3proxy",new com.scaleguard.server.s3proxy.S3ProxyRoute());
        routesMap.put("agents",new com.scaleguard.server.agents.AgentRoute());
        routesMap.put("agentlink",new com.scaleguard.server.agents.AgentLinkRoute());
        routesMap.put("cluster",new com.scaleguard.server.cluster.ClusterRoute());
        routesMap.put("backup",new com.scaleguard.server.cluster.BackupRoute());
        routesMap.put("history",new com.scaleguard.server.cluster.HistoryRoute());
        routesMap.put("audit",new com.scaleguard.server.security.AdminAudit());
        routesMap.put("alerts",new com.scaleguard.server.alerts.AlertsRoute());
        routesMap.put("assistant",new com.scaleguard.server.assistant.AssistantRoute());
        routesMap.put("botcheck",new com.scaleguard.server.security.BotCheck());
        routesMap.put("docker", new com.scaleguard.server.discovery.DockerDiscovery());
        routesMap.put("insights",new com.scaleguard.server.assistant.InsightsRoute());



    }

}
