package com.scaleguard.server.certificates;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.scaleguard.server.db.CertificateOrdersDB;
import com.scaleguard.server.db.DBModelSystem;
import com.scaleguard.server.http.reverse.ChallengeVerifiers;
import org.shredzone.acme4j.*;
import org.shredzone.acme4j.challenge.Challenge;
import org.shredzone.acme4j.challenge.Dns01Challenge;
import org.shredzone.acme4j.challenge.Http01Challenge;
import org.shredzone.acme4j.challenge.TokenChallenge;
import org.shredzone.acme4j.exception.AcmeException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import java.util.UUID;

public class CertificateManager {
    private static final Logger LOG = LoggerFactory.getLogger(CertificateManager.class);
    private static final ObjectMapper mapper = new ObjectMapper();

    /** The account with the certificate authority. Asked for each time, so an authority that was down at startup doesn't matter later. */
    private static AcmeContext context() throws AcmeException, IOException {
        return AcmeUtils.getContext();
    }

    // In-memory cache for loadAll — certificates rarely change but the UI polls frequently
    private volatile JsonNode cachedAll = null;
    private volatile long cacheTimestamp = 0;
    private static final long CACHE_TTL_MS = 30_000; // 30 seconds

    public void invalidateCache() {
        cachedAll = null;
        cacheTimestamp = 0;
    }

    public JsonNode loadAll() throws AcmeException, IOException {
        long now = System.currentTimeMillis();
        if (cachedAll != null && (now - cacheTimestamp) < CACHE_TTL_MS) {
            return cachedAll;
        }

        // Single query: read ALL records at once instead of N+1
        ArrayNode an = mapper.createArrayNode();
        List<JsonNode> parsed = new ArrayList<>();
        CertificateOrdersDB.getInstance().readAll().forEach(dms -> {
            try {
                if (dms.getPayload() != null && !dms.getPayload().isEmpty()) {
                    JsonNode cert = mapper.readTree(dms.getPayload());
                    if (FAILURES.containsKey(dms.getId())) ((com.fasterxml.jackson.databind.node.ObjectNode) cert).put("problem", FAILURES.get(dms.getId()));
                    parsed.add(cert);
                }
            } catch (IOException e) {
                LOG.warn("Failed to parse certificate payload for id={}", dms.getId(), e);
            }
        });
        // Sort by creationTime descending (most recent first)
        parsed.sort((a, b) -> Long.compare(
                b.has("creationTime") ? b.get("creationTime").asLong() : 0,
                a.has("creationTime") ? a.get("creationTime").asLong() : 0
        ));
        parsed.forEach(an::add);

        cachedAll = an;
        cacheTimestamp = now;
        return an;
    }

    public JsonNode orderCertificate(List<String> domains, String id) throws AcmeException, IOException {
        invalidateCache();
        LoadOrder loader = new LoadOrder(context());
        JsonNode order = loader.createOrder(domains, id == null ? UUID.randomUUID().toString() : id);
        com.scaleguard.server.acmechallengeroute.AcmeChannelgeRoute.invalidateTokenCache();
        return order;
    }

    public JsonNode checkStatus(String orderId) throws AcmeException, IOException {
        LoadOrder loader = new LoadOrder(context());
        return loader.loadOrderStatus(orderId);
    }

    public JsonNode readCertificates(String orderId) throws IOException {
        return AcmeUtils.readCertificate(orderId);
    }

    public void delete(String orderId) throws AcmeException, IOException {
        AcmeUtils.deleteCertificate(orderId);
        invalidateCache();
    }

    public JsonNode renewCertificate(String orderId) throws AcmeException, IOException {
        // Read existing DB record — domains are stored in the 'name' field as comma-separated values
        List<DBModelSystem> records;
        try {
            records = CertificateOrdersDB.getInstance().readItems("id", orderId);
        } catch (Exception e) {
            throw new IOException("Failed to read certificate: " + orderId, e);
        }
        if (records == null || records.isEmpty()) {
            throw new IOException("Certificate not found: " + orderId);
        }

        DBModelSystem record = records.get(0);
        String domainStr = record.getName();

        // Fallback: if name is empty, parse from the payload's json field
        if (domainStr == null || domainStr.trim().isEmpty()) {
            String payload = record.getPayload();
            if (payload != null) {
                JsonNode payloadNode = mapper.readTree(payload);
                JsonNode jsonField = payloadNode.get("json");
                if (jsonField != null) {
                    // json field is a stringified JSON — parse it
                    JsonNode inner = jsonField.isTextual() ? mapper.readTree(jsonField.asText()) : jsonField;
                    JsonNode identifiers = inner.get("identifiers");
                    if (identifiers != null && identifiers.isArray()) {
                        List<String> extracted = new ArrayList<>();
                        identifiers.forEach(id -> {
                            if (id.has("value")) extracted.add(id.get("value").asText());
                        });
                        domainStr = String.join(",", extracted);
                    }
                }
            }
        }

        if (domainStr == null || domainStr.trim().isEmpty()) {
            throw new IOException("No domains found for certificate: " + orderId);
        }

        List<String> domains = new ArrayList<>();
        for (String d : domainStr.split(",")) {
            String trimmed = d.trim();
            if (!trimmed.isEmpty()) domains.add(trimmed);
        }

        LOG.info("Renewing certificate {} for domains: {}", orderId, domains);

        // The old certificate stays saved and served until the new one is issued
        FAILURES.remove(orderId);
        JsonNode order;
        try {
            order = new LoadOrder(context()).replaceOrder(domains, orderId);
        } catch (Exception e) {
            failed(orderId, "Couldn't order a new certificate: " + CertificateJobs.reason(e));
            throw e;
        }
        com.scaleguard.server.acmechallengeroute.AcmeChannelgeRoute.invalidateTokenCache();
        invalidateCache();
        CertificateJobs.verify(orderId, 6);
        return order;
    }

    void failed(String id, String why) {
        FAILURES.put(id, why);
        invalidateCache();
    }

    public Order getOrder(String orderId) throws AcmeException, IOException {
        LoadOrder loader = new LoadOrder(context());
        return loader.loadOrder(orderId);
    }

    //c71175ea-bc39-44c1-a90e-210083ad549f
    private static final java.util.Map<String, String> FAILURES = new java.util.concurrent.ConcurrentHashMap<>();

    /** One verification of an order at a time: the console, the minute check and a renewal can all ask for it. */
    private static final java.util.Map<String, java.util.concurrent.locks.ReentrantLock> VERIFYING = new java.util.concurrent.ConcurrentHashMap<>();

    /** Why order {@code id} failed the last time it was verified, or null. */
    public static String lastFailure(String id) {
        return FAILURES.get(id);
    }

    /** The CA's own reason, e.g. "Invalid response from http://x/.well-known/acme-challenge/...: 404". */
    static String failure(Order order) {
        StringBuilder why = new StringBuilder();
        try {
            for (var auth : order.getAuthorizations())
                for (var ch : auth.getChallenges())
                    ch.getError().ifPresent(p -> why.append(why.isEmpty() ? "" : "; ").append(p.getDetail().orElse(p.toString())));
        } catch (Exception e) {
            LOG.debug("Couldn't read why order {} failed", order.getLocation(), e);
        }
        if (why.isEmpty()) order.getError().ifPresent(p -> why.append(p.getDetail().orElse(p.toString())));
        return why.isEmpty() ? "Let's Encrypt rejected the order without a reason" : why.toString();
    }

    /** {@code challengeType}: http, dns, or auto = http for every name that allows it and dns for the rest (wildcards). */
    public String verifyOrder(String id, String challengeType) throws AcmeException, IOException {
        var lock = VERIFYING.computeIfAbsent(id, k -> new java.util.concurrent.locks.ReentrantLock());
        lock.lock();
        try {
            return verify(id, challengeType);
        } catch (Exception e) {
            failed(id, CertificateJobs.reason(e));
            throw e;
        } finally {
            lock.unlock();
        }
    }

    private String verify(String id, String type) throws AcmeException, IOException {
        FAILURES.remove(id);
        Order order = getOrder(id);
        order.update();
        List<Challenge> challenges = new ArrayList<>();
        LOG.info("Location {}", order.getLocation());
        //String challengeType="http";//http or dns


        if (order.getStatus().equals(Status.PENDING)) {
            order.getAuthorizations().forEach(auth -> {
                if (auth.getStatus() == Status.VALID) return;      // proven recently, the authority remembers
                String challengeType = "auto".equalsIgnoreCase(type) ? auth.findChallenge(Http01Challenge.class).isPresent() ? "http" : "dns" : type;
                TokenChallenge challenge = null;
                Http01Challenge challengeHTTP = auth.findChallenge(Http01Challenge.class).orElse(null);
                Dns01Challenge challengeDNS = auth.findChallenge(Dns01Challenge.class).orElse(null);
                if ("http".equalsIgnoreCase(challengeType) && challengeHTTP != null) {
                    challenge = challengeHTTP;
                } else if ("dns".equalsIgnoreCase(challengeType) && challengeDNS != null) {
                    challenge = challengeDNS;

                }
//                TokenChallenge challenge= "http".equalsIgnoreCase(challengeType)?challengeHTTP:challengeDNS;
                if (challenge != null) {
                    try {
                        if ("dns".equalsIgnoreCase(challengeType)) {
                            ChallengeVerifiers.verifyDNS(AcmeUtils.dnsChallenge(auth));
                        } else {
                            ChallengeVerifiers.verifyHTTP(AcmeUtils.httpChallenge(auth));
                        }

                    } catch (AcmeException e) {
                        throw new RuntimeException(e);
                    }
                    try {
                        challenge.trigger();
                        challenges.add(challenge);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
            });
        }

        if (order.getStatus().equals(Status.READY)) {

            LOG.info("Executing Domain Order ###");
            order.execute(context().getDomainKeyPair());
            try {
                Thread.sleep(4000);
            } catch (InterruptedException e) {
                // FIX #9: Restore the interrupt flag before re-throwing so callers /
                // thread-pool frameworks can observe the interruption correctly.
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
        }

        int attempts = 10;
        while (order.getStatus() != Status.VALID && attempts-- > 0) {
            LOG.info("Checking status" + order.getStatus());

            if (order.getStatus() == Status.INVALID) {
                FAILURES.put(id, failure(order));
                LOG.info("Challenge failed for {}: {}", id, FAILURES.get(id));
                break;
            } else if (order.getStatus().equals(Status.READY)) {
                LOG.info("Executing inner ready" + order.getStatus());
                order.execute(context().getDomainKeyPair());
            }
            try {
                Thread.sleep(3000L);
            } catch (InterruptedException e) {
                // FIX #9: Restore the interrupt flag before re-throwing.
                Thread.currentThread().interrupt();
                throw new RuntimeException(e);
            }
            order.update();
        }

        if (order.getStatus().equals(Status.VALID)) {
            LOG.info("Final status {}", order.getStatus());

            AcmeUtils.saveCertificate(id, order, context());
        } else {
            AcmeUtils.saveOrder(order, id);
        }
        invalidateCache();
        return order.getStatus().toString();

    }


}
