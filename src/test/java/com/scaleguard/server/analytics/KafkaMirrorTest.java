package com.scaleguard.server.analytics;

import com.scaleguard.server.http.router.HostGroup;
import com.scaleguard.server.http.router.MirrorPolicy;
import com.scaleguard.server.http.router.RouteTable;
import com.scaleguard.server.http.router.SourceSystem;
import com.scaleguard.server.http.router.SystemLoader;
import com.scaleguard.server.http.router.TargetSystem;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.TopicPartition;
import org.junit.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class KafkaMirrorTest {

    private static byte[] value(String method, String uri, String body) throws Exception {
        TrafficMirror.Copy c = new TrafficMirror.Copy(null, null, method, uri, "[[\"Content-Type\",\"text/plain\"]]",
                body.getBytes(StandardCharsets.UTF_8));
        c.primaryStatus = 200;
        return KafkaMirror.encode(c);
    }

    @Test
    public void deliversInPartitionOrderAndHoldsTheQueueOnRetry() throws Exception {
        List<String> seen = Collections.synchronizedList(new ArrayList<>());
        AtomicInteger failsLeft = new AtomicInteger(1);
        com.sun.net.httpserver.HttpServer srv = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        srv.createContext("/", ex -> {
            String path = ex.getRequestURI().getPath();
            seen.add(path + " " + ex.getRequestHeaders().getFirst("Idempotency-Key"));
            int code = path.equals("/fail") && failsLeft.getAndDecrement() > 0 ? 503 : 200;
            ex.sendResponseHeaders(code, -1);
            ex.close();
        });
        srv.start();
        try {
            MirrorPolicy p = new MirrorPolicy();
            p.setName("m");
            p.setUrl("http://127.0.0.1:" + srv.getAddress().getPort());
            p.setDurable(true);
            p.setTransport("kafka");
            TargetSystem t = new TargetSystem();
            t.setId("t-kafka");
            t.setMirrors(List.of(p));
            RouteTable.setLoader(new SystemLoader() {
                public List<HostGroup> loadHostGroups() { return new ArrayList<>(); }
                public List<TargetSystem> loadTargets(List<HostGroup> hgs) { return new ArrayList<>(); }
                public List<SourceSystem> loadSources() { return new ArrayList<>(); }
            });
            RouteTable.getInstance().getTargetSystems().put(t.getId(), t);

            MirrorLane lane = MirrorLane.of("t-kafka", "m");
            TopicPartition tp = new TopicPartition("topic", 0);
            MockConsumer<String, byte[]> consumer = new MockConsumer<>(OffsetResetStrategy.EARLIEST);
            KafkaMirror.Pump pump = new KafkaMirror.Pump(lane, consumer, "topic");
            consumer.rebalance(List.of(tp));
            consumer.updateBeginningOffsets(Map.of(tp, 0L));
            consumer.updateEndOffsets(Map.of(tp, 3L));
            byte[] a = value("POST", "/a", "1"), f = value("POST", "/fail", "2"), b = value("POST", "/b", "3");
            consumer.addRecord(new ConsumerRecord<>("topic", 0, 0, lane.key, a));
            consumer.addRecord(new ConsumerRecord<>("topic", 0, 1, lane.key, f));
            consumer.addRecord(new ConsumerRecord<>("topic", 0, 2, lane.key, b));

            pump.step();   // /a delivered, /fail 503 → seek back; /b must not overtake it
            assertEquals(List.of("/a t-kafka:m@0:0", "/fail t-kafka:m@0:1"), seen);
            assertEquals(1L, consumer.committed(java.util.Set.of(tp)).get(tp).offset());
            assertEquals(1L, consumer.position(tp));

            consumer.addRecord(new ConsumerRecord<>("topic", 0, 1, lane.key, f));   // the broker returns them again
            consumer.addRecord(new ConsumerRecord<>("topic", 0, 2, lane.key, b));
            pump.step();
            assertEquals("the retry keeps its idempotency key, then the rest follows in order",
                    List.of("/a t-kafka:m@0:0", "/fail t-kafka:m@0:1", "/fail t-kafka:m@0:1", "/b t-kafka:m@0:2"), seen);
            assertEquals(3L, consumer.committed(java.util.Set.of(tp)).get(tp).offset());
            assertEquals(3, lane.delivered.sum());
        } finally {
            srv.stop(0);
        }
    }
}
