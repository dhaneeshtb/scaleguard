package com.scaleguard.server.http.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scaleguard.server.certificates.CertificatesRoute;
import com.scaleguard.server.db.DBModelSystem;
import com.scaleguard.server.db.HostGroupsDB;
import com.scaleguard.server.db.SourceSystemDB;
import com.scaleguard.server.db.TargetSystemDB;
import com.scaleguard.server.system.SystemManager;
import io.netty.handler.ssl.CertificateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Flow;
import java.util.concurrent.SubmissionPublisher;
import java.util.stream.Collectors;

public class ConfigManager {
    private static final Logger logger
            = LoggerFactory.getLogger(ConfigManager.class);


    public static ObjectMapper mapper = new ObjectMapper();

    static SubmissionPublisher<SourceSystem> publisher= new SubmissionPublisher<>();

    public static Flow.Publisher<SourceSystem> getPublisher() {
        return publisher;
    }

    /** Tells the server about a route so it opens a listener if the route uses a new port. */
    public static void announce(SourceSystem ss) {
        publisher.submit(ss);
    }


    public static JsonNode update(String type, String method, String[] params, String json) throws Exception {
        JsonNode out = null;
        switch (type) {

            case "renewcert":
                if ("post".equalsIgnoreCase(method)) {
                    List<DBModelSystem> ssList = SourceSystemDB.getInstance().readItems("id", List.of(params[params.length - 1]));
                    if(ssList.size()>0){
                        SourceSystem ss=  mapper.readValue(ssList.get(0).getPayload(),SourceSystem.class);
                        try {
                            renewSourceCertificate(ss);
                        }catch (Exception e){
                            throw new RuntimeException("failed to renew certificate");
                        }
                        out = mapper.valueToTree(ss);
                    }else{
                        throw new RuntimeException("invalid source id");
                    }
                } else {
                    throw new RuntimeException("not allowed");
                }
                break;

            case "quickmapping":
                out = QuickSystemMapper.mapSystem(mapper.readTree(json));
                break;
            case "sourcesystems":
                if ("delete".equalsIgnoreCase(method)) {
                    SourceSystemDB.getInstance().delete(params[params.length - 1]);
                    RouteTable.getInstance().deleteSource(params[params.length - 1]);
                } else {
                    SourceSystem ss = mapper.readValue(json, SourceSystem.class);
                    String loginProblem = ss.getLoginGuard() == null ? null : ss.getLoginGuard().problem();
                    if (loginProblem != null) throw new IllegalArgumentException(loginProblem);
                    checkMerged(ss);
                    update(ss);
                    out = mapper.valueToTree(ss);
                }
                break;
            case "targetsystems":
                if ("delete".equalsIgnoreCase(method)) {
                    TargetSystemDB.getInstance().delete(params[params.length - 1]);
                    RouteTable.getInstance().deleteTarget(params[params.length - 1]);

                } else{
                    TargetSystem ts = mapper.readValue(json, TargetSystem.class);
                    if (ts.problem() != null) throw new IllegalArgumentException(ts.problem());
                    update(ts);
                    out = mapper.valueToTree(ts);
                }
                break;

            case "hostgroups":
                if ("delete".equalsIgnoreCase(method)) {
                    HostGroupsDB.getInstance().delete(params[params.length - 1]);
                    RouteTable.getInstance().deleteHost(params[params.length - 1]);

                } else {
                    HostGroup hg = LocalSystemLoader.mapper.readValue(json, HostGroup.class);
                    update(hg);
                    out = LocalSystemLoader.mapper.valueToTree(hg);
                }
                break;
            default:
                break;


        }
        return out;
    }

    /** Validates a route as it will be once saved: an update may send only some fields. */
    private static void checkMerged(SourceSystem ss) {
        SourceSystem merged = new SourceSystem();
        if (ss.getId() != null) RouteTable.getInstance().getSourceSystsems().stream().filter(s -> ss.getId().equalsIgnoreCase(s.getId()))
                .findFirst().ifPresent(cur -> copy(cur, merged));
        copy(ss, merged);
        String problem = merged.problem();
        if (problem != null) throw new IllegalArgumentException(problem);
        if (merged.externalTokens()) com.scaleguard.server.security.oauth.ExternalTokens.refreshIfDue(merged);
    }

    public static void update(HostGroup s) {
        final HostGroup fHg;

        if(s.getId()==null){
            s.setId(UUID.randomUUID().toString());
            RouteTable.getInstance().getHostGroups().add(s);
            fHg=s;
            try {
                HostGroupsDB.getInstance().create(toDBModel(s));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }

        }else{
            HostGroup hostGroup = RouteTable.getInstance().getHostGroups().stream().filter(hg -> hg.getId().equalsIgnoreCase(s.getId())).findFirst().get();
            boolean wasOff = !hostGroup.isActive();
            copy(s,hostGroup);
            if (wasOff && hostGroup.isActive()) hostGroup.markBack();
            fHg=hostGroup;
            try {
                // Persist the merged record — saving only the incoming fields would wipe everything not sent.
                HostGroupsDB.getInstance().edit(toDBModel(hostGroup));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }

        }
        RouteTable.getInstance().getTargetSystems().values().forEach(ss -> {
            if (ss.getHostGroupId() != null && ss.getHostGroupId().equalsIgnoreCase(fHg.getGroupId())) {
                if (ss.getHostGroups() == null) {
                    ss.setHostGroups(new java.util.ArrayList<>());
                }
                // Avoid adding the same host entry twice on repeated updates
                boolean alreadyPresent = ss.getHostGroups().stream()
                        .anyMatch(h -> h.getId() != null && h.getId().equalsIgnoreCase(fHg.getId()));
                if (!alreadyPresent) {
                    ss.getHostGroups().add(fHg);
                }
            }
        });
        RouteTable.getInstance().remapSourceSystems();


    }

    public static void update(TargetSystem ss) {
        final TargetSystem fTs;

        if(ss.getId()==null){
            ss.setId(UUID.randomUUID().toString());
            RouteTable.getInstance().getTargetSystems().put(ss.getGroupId(), ss);
            fTs=ss;
            try {
                TargetSystemDB.getInstance().create(toDBModel(fTs));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }else{
            TargetSystem hostGroup = RouteTable.getInstance().getTargetSystems().values().stream().filter(hg -> hg.getId().equalsIgnoreCase(ss.getId())).findFirst().orElse(null);
            if (hostGroup == null) {
                throw new IllegalArgumentException("Target system " + ss.getId() + " not found");
            }
            copy(ss,hostGroup);
            fTs=hostGroup;
            try {
                // Persist the merged record — saving only the incoming fields would wipe everything not sent.
                TargetSystemDB.getInstance().edit(toDBModel(hostGroup));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }
        if (fTs.getHostGroupId() != null) {
            final TargetSystem live = fTs;
            live.setHostGroups(RouteTable.getInstance().getHostGroups().stream().filter(s -> s.getGroupId().equals(live.getHostGroupId())).collect(Collectors.toList()));
        }
        RouteTable.getInstance().remapSourceSystems();
    }

    public static void update(SourceSystem ss) {
        if(ss.getId()==null){
            ss.setId(UUID.randomUUID().toString());
            RouteTable.getInstance().getSourceSystsems().add(ss);
            try {
                SourceSystemDB.getInstance().create(toDBModel(ss));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
            publisher.submit(ss);
            RouteTable.getInstance().remapSourceSystems();
            // DNS check, order and validation take up to a minute: in the background, so saving returns at once
            if (ss.isAutoProcure() && (ss.getCertificateId() == null || ss.getCertificateId().isEmpty()))
                com.scaleguard.server.certificates.CertificateJobs.issue(ss);
            return;
        }else{
            SourceSystem hostGroup = RouteTable.getInstance().getSourceSystsems().stream().filter(hg -> hg.getId().equalsIgnoreCase(ss.getId())).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("Source system " + ss.getId() + " not found"));
            copy(ss,hostGroup);
            try {
                // Persist the merged record — saving only the incoming fields would wipe everything not sent.
                SourceSystemDB.getInstance().edit(toDBModel(hostGroup));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }

        }
        publisher.submit(ss);
        RouteTable.getInstance().remapSourceSystems();
    }

    public static boolean renewSourceCertificate(SourceSystem ss) {
        boolean isCertificateOrdered = false;
        try {
            if (ss.getCertificateId() != null && !ss.getCertificateId().isEmpty()) {
                CertificatesRoute.getCm().renewCertificate(ss.getCertificateId());
                isCertificateOrdered = true;
            } else {
                isCertificateOrdered = orderCertificate(ss);
            }
            if (isCertificateOrdered) {
                SourceSystemDB.getInstance().edit(toDBModel(ss));
                // FIX #1: Do NOT call verifyOrder() here immediately after renewCertificate().
                // The ACME challenge cannot be satisfied before the new order has been saved
                // and the challenge token is registered. The background CertificateRenewalWatcher
                // will detect the pending/ready status and call verifyOrder() on the next cycle.
                logger.info("Certificate renewal ordered for {} — background verifier will complete verification",
                        ss.getHost());
            } else {
                throw new RuntimeException("failed to order certificate");
            }
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return isCertificateOrdered;
    }

    public static boolean orderCertificate(SourceSystem ss){
        boolean isCertificateOrdered=false;
        if(ss.isAutoProcure() && (ss.getCertificateId()==null || ss.getCertificateId().isEmpty())) {
            try {
                boolean isMapped =  SystemManager.isSystemMapped(ss.getHost());
                if(isMapped) {
                    CertificateStore.CertificateInfo certInfo =  CertificateStore.get(ss.getHost());
                    if(certInfo==null) {
                        String certificateId = UUID.randomUUID().toString();
                        CertificatesRoute.getCm().orderCertificate(List.of(ss.getHost()), certificateId);
                        ss.setCertificateId(certificateId);
                        isCertificateOrdered = true;
                    }else{
                        ss.setCertificateId(certInfo.getId());
                    }
                }else{
                    logger.error("unable to autoprocure the certificate : host not mapped");
                }
            } catch (Exception e) {
                // FIX #8: Route through SLF4J so the error appears in the configured log
                // appender (file, JSON, etc.) instead of stderr only.
                logger.error("Failed to order certificate for host {}: {}", ss.getHost(), e.getMessage(), e);
            }
        }
        return isCertificateOrdered;
    }

    public static DBModelSystem toDBModel(SourceSystem d){
        DBModelSystem dm = new DBModelSystem();
        dm.setId(d.getId()!=null?d.getId():UUID.randomUUID().toString());
        dm.setName(d.getName()!=null?d.getName():d.getGroupId());
        dm.setMts(System.currentTimeMillis());
        dm.setUts(System.currentTimeMillis());
        dm.setGroupId(d.getGroupId());
        dm.setPayload(mapper.valueToTree(d).toString());
        return dm;
    }

    public static DBModelSystem toDBModel(TargetSystem d){
        DBModelSystem dm = new DBModelSystem();
        dm.setId(d.getId()!=null?d.getId():UUID.randomUUID().toString());
        dm.setName(d.getGroupId());
        dm.setMts(System.currentTimeMillis());
        dm.setUts(System.currentTimeMillis());
        dm.setGroupId(d.getGroupId());
        com.fasterxml.jackson.databind.JsonNode tree = mapper.valueToTree(d);
        if (tree instanceof com.fasterxml.jackson.databind.node.ObjectNode on) {
            on.remove("hostGroups"); // runtime-only: rebuilt from the host groups table on load
        }
        dm.setPayload(tree.toString());
        return dm;
    }
    public static DBModelSystem toDBModel(HostGroup d){
        DBModelSystem dm = new DBModelSystem();
        dm.setId(d.getId()!=null?d.getId():UUID.randomUUID().toString());
        dm.setName(d.getGroupId());
        dm.setMts(System.currentTimeMillis());
        dm.setUts(System.currentTimeMillis());
        dm.setGroupId(d.getGroupId());
        dm.setPayload(mapper.valueToTree(d).toString());
        return dm;
    }

    private static void copy(Object source,Object target){
        Field[] fields = source.getClass().getDeclaredFields();
        for(Field f:fields){
            int mod = f.getModifiers();
            // runtime state (transient or final, e.g. a host's passive-health record and open-connection count) and constants are never copied
            if (java.lang.reflect.Modifier.isStatic(mod) || java.lang.reflect.Modifier.isTransient(mod) || java.lang.reflect.Modifier.isFinal(mod)) continue;
            f.setAccessible(true);
            try {
                Object o=f.get(source);
                if(o!=null)
                    f.set(target,f.get(source));
            } catch (IllegalAccessException e) {
                throw new RuntimeException(e);
            }
        }

    }
}
