package com.scaleguard.server.certificates;

import com.scaleguard.server.concurrent.VirtualThreads;
import com.scaleguard.server.db.CertificateOrdersDB;
import com.scaleguard.server.db.DBModelSystem;
import com.scaleguard.server.http.router.ConfigManager;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.system.SystemAdapter;
import io.netty.handler.ssl.CertificateStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Gets a source system its certificate in the background — DNS check, order, Let's Encrypt validation — so saving a
 * mapping returns at once, and keeps how far it got (and why it stopped) for the admin UI to show.
 */
public final class CertificateJobs {
    private static final Logger LOG = LoggerFactory.getLogger(CertificateJobs.class);
    private static final Map<String, Map<String, Object>> PROGRESS = new ConcurrentHashMap<>();
    private static final Set<String> RUNNING = ConcurrentHashMap.newKeySet();
    private static final Set<String> OPEN = Set.of("PENDING", "READY", "PROCESSING");

    private CertificateJobs() {
    }

    /** Starts getting {@code ss} its certificate, unless that is already under way for its host. */
    public static void issue(SourceSystem ss) {
        String host = ss.getHost().toLowerCase();
        if (!RUNNING.add(host)) return;
        set(host, "checking", "Checking that " + host + " points to this server", ss.getCertificateId());
        VirtualThreads.submit("cert-issue-" + host, () -> {
            try {
                run(ss, host);
            } catch (Exception e) {
                LOG.warn("Certificate for {} failed", host, e);
                set(host, "failed", reason(e), ss.getCertificateId());
            } finally {
                RUNNING.remove(host);
            }
        });
    }

    private static final Set<String> VERIFYING = ConcurrentHashMap.newKeySet();

    /** Completes a placed order in the background, up to {@code tries} times 10 seconds apart; after that the minute check goes on. */
    static void verify(String id, int tries) {
        if (!VERIFYING.add(id)) return;
        VirtualThreads.submit("cert-verify-" + id, () -> {
            try {
                for (int n = 1; n <= tries; n++) {
                    try {
                        String status = CertificatesRoute.getCm().verifyOrder(id, "auto");
                        LOG.info("Certificate {}: verification says {}", id, status);
                        if ("valid".equalsIgnoreCase(status) || "invalid".equalsIgnoreCase(status)) return;
                    } catch (Exception e) {
                        LOG.warn("Certificate {} isn't verified yet: {}", id, reason(e));
                    }
                    if (n < tries) Thread.sleep(10_000);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                VERIFYING.remove(id);
            }
        });
    }

    /** Starts it again for the routed source system serving {@code host}; false when there is none that procures one. */
    public static boolean retry(String host) {
        SourceSystem ss = RouteTable.getInstance().getSourceSystsems().stream()
                .filter(s -> s.isAutoProcure() && host.equalsIgnoreCase(s.getHost())).findFirst().orElse(null);
        if (ss == null) return false;
        issue(ss);
        return true;
    }

    /** state: checking | ordering | verifying | issued | failed | none. A certificate being served always reads "issued". */
    public static Map<String, Object> progress(String host) {
        String h = host.toLowerCase();
        CertificateStore.CertificateInfo have = CertificateStore.get(h);
        Map<String, Object> p = PROGRESS.get(h);
        if (have != null) return state(h, "issued", "Certificate issued: https://" + h + " is live", have.getId());
        if (p != null && "verifying".equals(p.get("state")) && p.get("certificateId") != null) {
            String why = CertificateManager.lastFailure((String) p.get("certificateId"));   // the background re-check failed it
            if (why != null) return state(h, "failed", "Let's Encrypt couldn't validate " + h + ": " + why, (String) p.get("certificateId"));
        }
        if (p != null) return p;
        return state(h, "none", "No certificate requested for " + h + " yet", null);
    }

    static void run(SourceSystem ss, String host) throws Exception {
        CertificateStore.CertificateInfo have = CertificateStore.get(host);
        if (have != null) {
            attach(ss, have.getId());
            set(host, "issued", "Certificate issued: https://" + host + " is live", have.getId());
            return;
        }
        String dns = SystemAdapter.dnsProblem(host);
        if (dns != null) {
            set(host, "failed", dns, ss.getCertificateId());
            return;
        }
        String id = ss.getCertificateId();
        if (!isOpen(id)) {
            id = UUID.randomUUID().toString();
            set(host, "ordering", "Requesting a certificate from Let's Encrypt", id);
            CertificatesRoute.getCm().orderCertificate(List.of(host), id);
            attach(ss, id);
        }
        set(host, "verifying", "Let's Encrypt is checking http://" + host + "/.well-known/acme-challenge/…", id);
        String status = CertificatesRoute.getCm().verifyOrder(id, "http");
        if ("valid".equalsIgnoreCase(status)) {
            set(host, "issued", "Certificate issued: https://" + host + " is live", id);
        } else if ("invalid".equalsIgnoreCase(status)) {
            set(host, "failed", "Let's Encrypt couldn't validate " + host + ": " + CertificateManager.lastFailure(id), id);
        } else {
            set(host, "verifying", "Let's Encrypt is still validating (" + status.toLowerCase() + "). ScaleGuard checks again every minute.", id);
        }
    }

    private static boolean isOpen(String id) {
        if (id == null || id.isEmpty()) return false;
        try {
            List<DBModelSystem> rows = CertificateOrdersDB.getInstance().readItems("id", id);
            return !rows.isEmpty() && rows.get(0).getStatus() != null && OPEN.contains(rows.get(0).getStatus().toUpperCase());
        } catch (Exception e) {
            return false;
        }
    }

    /** Links the certificate to the source system so renewals find it. */
    private static void attach(SourceSystem ss, String id) {
        if (id == null || id.equals(ss.getCertificateId()) || ss.getId() == null) return;
        ss.setCertificateId(id);
        ConfigManager.update(ss);
    }

    static String reason(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && (t.getMessage() == null || t.getMessage().startsWith(t.getCause().getClass().getName()))) t = t.getCause();
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }

    private static void set(String host, String state, String message, String certificateId) {
        PROGRESS.put(host, state(host, state, message, certificateId));
    }

    private static Map<String, Object> state(String host, String state, String message, String certificateId) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("host", host);
        m.put("state", state);
        m.put("message", message);
        m.put("certificateId", certificateId);
        m.put("updated", System.currentTimeMillis());
        return m;
    }
}
