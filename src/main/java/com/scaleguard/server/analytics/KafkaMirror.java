package com.scaleguard.server.analytics;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.scaleguard.server.application.AsyncEngines;
import com.scaleguard.server.http.router.MirrorPolicy;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRebalanceListener;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The Kafka transport: durable copies are produced to a topic keyed by the mirror (so all of a mirror's copies land on
 * one partition, in the order the broker received them, whichever node produced them), and one consumer per mirror
 * (consumer group {@code scaleguard-mirror.<key>}: one node delivers at a time) delivers them in partition order with
 * {@link MirrorLane#attempt}. A copy to retry is not committed: the consumer seeks back to it, so nothing after it
 * overtakes it. Rejected and dead copies are committed and kept in the embedded queue for inspection and retry.
 * Brokers come from an Async Engine of type kafka ({@code kafkaEngine}, id or name). The producer is idempotent with
 * acks=all, so a broker failover does not reorder or duplicate.
 */
final class KafkaMirror implements MirrorTransport {

    static final KafkaMirror INSTANCE = new KafkaMirror();
    private static final Logger LOG = LoggerFactory.getLogger(KafkaMirror.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Map<String, Producer<String, byte[]>> PRODUCERS = new ConcurrentHashMap<>();   // by brokers
    private static final Map<String, Pump> PUMPS = new ConcurrentHashMap<>();                           // by mirror key

    private KafkaMirror() {}

    static String brokers(MirrorPolicy p) {
        String ref = p.getKafkaEngine();
        if (ref == null || ref.isBlank()) return null;
        for (AsyncEngines.WrappedAsyncEngineRecord e : AsyncEngines.get().values()) {
            if ((ref.equals(e.getId()) || ref.equals(e.getName())) && "kafka".equalsIgnoreCase(e.getType()) && e.getPayload() != null) {
                String b = e.getPayload().path("brokers").asText("");
                return b.isBlank() ? null : b;
            }
        }
        return null;
    }

    static String topic(MirrorLane l, MirrorPolicy p) {
        String t = p.getTopic();
        return t != null && !t.isBlank() ? t.trim() : ("scaleguard-mirror." + l.targetId + "." + l.name).replaceAll("[^A-Za-z0-9._-]", "_");
    }

    @Override
    public void publish(TrafficMirror.Copy c) {
        MirrorLane l = c.lane;
        String brokers = brokers(c.p);
        if (brokers == null) {
            l.dropped.increment();
            l.error("Kafka engine '" + c.p.getKafkaEngine() + "' not found (add it on the Async Engines page); copy dropped");
            return;
        }
        ensure(l, c.p);
        byte[] value;
        try {
            value = encode(c);
        } catch (IOException e) {
            l.dropped.increment();
            l.error("Could not encode copy: " + e.getMessage());
            return;
        }
        // send() only buffers; the callback runs on the producer's I/O thread
        PRODUCERS.computeIfAbsent(brokers, KafkaMirror::producer).send(new ProducerRecord<>(topic(l, c.p), l.key, value), (md, err) -> {
            if (err != null) {
                l.dropped.increment();
                l.error("Kafka produce failed: " + err.getMessage());
            }
        });
    }

    /** Starts this node's consumer for a Kafka mirror (no-op when running or when the engine is missing). */
    static void ensure(MirrorLane l, MirrorPolicy p) {
        if (PUMPS.containsKey(l.key)) return;
        String brokers = brokers(p);
        if (brokers == null) return;
        PUMPS.computeIfAbsent(l.key, k -> {
            Pump pump = new Pump(l, consumer(brokers, l.key), topic(l, p));
            Thread.ofVirtual().name("sg-mirror-kafka-" + k).start(pump::run);
            return pump;
        });
    }

    private static Producer<String, byte[]> producer(String brokers) {
        Properties pr = new Properties();
        pr.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, brokers);
        pr.put(ProducerConfig.ACKS_CONFIG, "all");
        pr.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);   // keeps order on retries (with up to 5 in flight)
        pr.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        pr.put(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        pr.put(ProducerConfig.CLIENT_ID_CONFIG, "scaleguard-mirror");
        return new KafkaProducer<>(pr, new StringSerializer(), new ByteArraySerializer());
    }

    private static Consumer<String, byte[]> consumer(String brokers, String key) {
        Properties pr = new Properties();
        pr.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, brokers);
        pr.put(ConsumerConfig.GROUP_ID_CONFIG, ("scaleguard-mirror." + key).replaceAll("[^A-Za-z0-9._-]", "_"));
        pr.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        pr.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        pr.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, 100);
        pr.put(ConsumerConfig.MAX_POLL_INTERVAL_MS_CONFIG, 600_000);   // a page of slow deliveries plus a 30 s backoff
        return new KafkaConsumer<>(pr, new StringDeserializer(), new ByteArrayDeserializer());
    }

    static byte[] encode(TrafficMirror.Copy c) throws IOException {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ts", c.ts);
        m.put("method", c.method);
        m.put("uri", c.uri);
        m.put("headers", c.headers);
        m.put("body", Base64.getEncoder().encodeToString(c.body));
        m.put("primaryStatus", c.primaryStatus);
        return MAPPER.writeValueAsBytes(m);
    }

    /**
     * One mirror's consumer. {@link #step} is one poll-and-deliver round (driven by a MockConsumer in tests).
     * Not thread-safe: one thread runs it.
     */
    static final class Pump {
        private final MirrorLane lane;
        private final Consumer<String, byte[]> consumer;
        private final Map<String, MirrorLedger.Entry> chained = new HashMap<>();   // ledger entries made for records not yet committed
        private final Map<Integer, Long> ledgerUpTo = new HashMap<>();             // partition → highest offset already in the ledger (restart)
        private String headRef;
        private int headAttempts;
        private long lagCheckedMs;
        private volatile boolean stopped;

        Pump(MirrorLane lane, Consumer<String, byte[]> consumer, String topic) {
            this.lane = lane;
            this.consumer = consumer;
            consumer.subscribe(List.of(topic), new ConsumerRebalanceListener() {
                @Override
                public void onPartitionsRevoked(Collection<TopicPartition> parts) {
                    chained.clear();      // another node continues from the last commit
                    headRef = null;
                }

                @Override
                public void onPartitionsAssigned(Collection<TopicPartition> parts) {}
            });
            try {
                Object[] head = MirrorQueueStore.isStarted() ? MirrorLedger.heads().get(lane.key) : null;
                String ref = head == null ? null : (String) head[2];
                if (ref != null && ref.contains("@")) {   // key@partition:offset
                    String[] po = ref.substring(ref.lastIndexOf('@') + 1).split(":");
                    ledgerUpTo.put(Integer.parseInt(po[0]), Long.parseLong(po[1]));
                }
            } catch (Exception e) {
                lane.error("Could not read the ledger head: " + e.getMessage());
            }
        }

        void run() {
            try {
                while (!stopped) {
                    try {
                        step();
                    } catch (InterruptedException e) {
                        return;
                    } catch (Exception e) {
                        lane.error("Kafka delivery: " + e);
                        LOG.warn("Mirror {} Kafka delivery failed: {}", lane.key, e.toString());
                        Thread.sleep(1000);
                    }
                }
            } catch (InterruptedException ignored) {
                // shutting down
            } finally {
                PUMPS.remove(lane.key, this);
                lane.kafkaPending = -1;
                consumer.close();
            }
        }

        /** Polls once and delivers in partition order; stops at a copy to retry (seeks back so it comes again). */
        void step() throws Exception {
            MirrorPolicy p = lane.policy();
            if (p == null || !p.enabled() || !p.kafka()) {   // removed, disabled or switched to another transport
                stopped = true;
                return;
            }
            if (lane.paused) {
                consumer.pause(consumer.assignment());
                consumer.poll(Duration.ofMillis(500));        // stays in the group while paused
                updateLag();
                return;
            }
            consumer.resume(consumer.paused());
            ConsumerRecords<String, byte[]> records = consumer.poll(Duration.ofMillis(500));
            Map<TopicPartition, OffsetAndMetadata> commit = new HashMap<>();
            List<MirrorLedger.Outcome> outcomes = new ArrayList<>();
            List<MirrorLane.Row> failedRows = new ArrayList<>();
            List<String> states = new ArrayList<>(), errors = new ArrayList<>();
            List<Integer> statuses = new ArrayList<>();
            try {
                prepareLedger(p, records);
                for (TopicPartition tp : records.partitions()) {
                    for (ConsumerRecord<String, byte[]> rec : records.records(tp)) {
                        lane.kafkaHeadTs = rec.timestamp();
                        if (!lane.key.equals(rec.key())) {   // another mirror sharing the topic
                            commit.put(tp, new OffsetAndMetadata(rec.offset() + 1));
                            continue;
                        }
                        String ref = ref(tp, rec.offset());
                        MirrorLane.Row r = row(rec, ref, chained.get(ref));
                        if (r == null) {
                            lane.error("Unreadable record at " + ref + " skipped");
                            commit.put(tp, new OffsetAndMetadata(rec.offset() + 1));
                            continue;
                        }
                        if (ref.equals(headRef)) r = r.withAttempts(headAttempts);
                        MirrorLane.Attempt a = lane.attempt(p, r);
                        MirrorLedger.Outcome o = MirrorLane.outcome(r, a);
                        if (o != null) outcomes.add(o);
                        if (a.result() == MirrorLane.Result.RETRY) {
                            headRef = ref;
                            headAttempts = r.attempts() + 1;
                            consumer.seek(tp, rec.offset());   // nothing after it may overtake it
                            break;
                        }
                        if (a.result() != MirrorLane.Result.DELIVERED) {
                            failedRows.add(r);
                            states.add(a.result() == MirrorLane.Result.DEAD ? "dead" : "rejected");
                            statuses.add(a.status());
                            errors.add(a.why());
                        }
                        commit.put(tp, new OffsetAndMetadata(rec.offset() + 1));
                        chained.remove(ref);
                        if (ref.equals(headRef)) headRef = null;
                    }
                }
            } finally {
                // failed copies are kept before their offsets are committed, so none is lost
                MirrorQueueStore.keepFailed(lane, failedRows, states, statuses, errors);
                if (!commit.isEmpty()) consumer.commitSync(commit);
                MirrorLedger.outcomes(lane.key, outcomes);
                if (headRef == null) lane.kafkaHeadTs = 0;
                updateLag();
            }
            if (headRef != null) lane.backoff(headAttempts);
        }

        /** Chains ledger entries for this poll's new records, in partition order, in one batch. */
        private void prepareLedger(MirrorPolicy p, ConsumerRecords<String, byte[]> records) throws Exception {
            if (!p.ledger() || !MirrorQueueStore.isStarted()) return;
            List<MirrorLedger.Entry> fresh = new ArrayList<>();
            for (TopicPartition tp : records.partitions()) {
                for (ConsumerRecord<String, byte[]> rec : records.records(tp)) {
                    String ref = ref(tp, rec.offset());
                    if (!lane.key.equals(rec.key()) || chained.containsKey(ref)) continue;
                    if (rec.offset() <= ledgerUpTo.getOrDefault(tp.partition(), -1L)) {   // chained before a restart
                        MirrorLedger.Entry e = MirrorLedger.bySource(lane.key, ref);
                        if (e != null) chained.put(ref, e);
                        continue;
                    }
                    JsonNode n = MAPPER.readTree(rec.value());
                    MirrorLedger.Entry e = MirrorLedger.Entry.next(lane.key, lane.ledgerSeq.incrementAndGet(), n.path("ts").asLong(),
                            n.path("method").asText(), n.path("uri").asText(), Base64.getDecoder().decode(n.path("body").asText("")),
                            n.path("primaryStatus").asInt(), lane.ledgerHead, ref);
                    lane.ledgerHead = e.hash();
                    chained.put(ref, e);
                    ledgerUpTo.put(tp.partition(), rec.offset());
                    fresh.add(e);
                }
            }
            MirrorLedger.append(fresh);
        }

        private void updateLag() {
            long now = System.currentTimeMillis();
            if (now - lagCheckedMs < 2000) return;
            lagCheckedMs = now;
            try {
                var parts = consumer.assignment();
                long lag = 0;
                for (Map.Entry<TopicPartition, Long> e : consumer.endOffsets(parts).entrySet()) {
                    lag += Math.max(0, e.getValue() - consumer.position(e.getKey()));
                }
                lane.kafkaPending = lag + (headRef != null ? 1 : 0);
            } catch (Exception e) {
                lane.kafkaPending = -1;
            }
        }

        private String ref(TopicPartition tp, long offset) {
            return lane.key + "@" + tp.partition() + ":" + offset;
        }

        private static MirrorLane.Row row(ConsumerRecord<String, byte[]> rec, String ref, MirrorLedger.Entry ledger) {
            try {
                JsonNode n = MAPPER.readTree(rec.value());
                return new MirrorLane.Row(rec.offset(), n.path("ts").asLong(), n.path("method").asText(), n.path("uri").asText(),
                        n.path("headers").asText("[]"), Base64.getDecoder().decode(n.path("body").asText("")), n.path("primaryStatus").asInt(),
                        0, ref, ledger == null ? 0 : ledger.seq(), ledger == null ? null : ledger.hash(), ledger == null ? null : ledger.prev());
            } catch (Exception e) {
                return null;
            }
        }
    }
}
