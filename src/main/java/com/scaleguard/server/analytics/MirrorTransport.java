package com.scaleguard.server.analytics;

import com.scaleguard.server.http.router.MirrorPolicy;

/**
 * Where a durable mirror's copies go to be delivered in order, with retries. Implementations: the embedded DuckDB
 * queue ({@link MirrorQueueStore}) and Kafka ({@link KafkaMirror}). A new engine is a new implementation plus one
 * line in {@link #of}; the hot path and the delivery rules ({@link MirrorLane#attempt}) stay as they are.
 */
interface MirrorTransport {

    /** Takes a copy whose primary has answered. Called on an I/O thread: must not block. */
    void publish(TrafficMirror.Copy c);

    static MirrorTransport of(MirrorPolicy p) {
        return p.kafka() ? KafkaMirror.INSTANCE : MirrorQueueStore.INSTANCE;
    }
}
