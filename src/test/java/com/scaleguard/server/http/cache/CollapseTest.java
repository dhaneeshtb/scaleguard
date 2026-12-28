package com.scaleguard.server.http.cache;

import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.*;

public class CollapseTest {

    private final EmbeddedChannel ch = new EmbeddedChannel(new ChannelInboundHandlerAdapter());
    private final ChannelHandlerContext ctx = ch.pipeline().firstContext();
    private final AtomicInteger resumed = new AtomicInteger();

    @Test
    public void oneLeadsTheOthersResumeWhenItIsDone() {
        assertTrue(Collapse.lead(ctx, "k1", resumed::incrementAndGet));
        assertFalse(Collapse.lead(ctx, "k1", resumed::incrementAndGet));
        assertFalse(Collapse.lead(ctx, "k1", resumed::incrementAndGet));
        assertTrue(Collapse.lead(ctx, "k2", resumed::incrementAndGet));
        ch.runPendingTasks();
        assertEquals(0, resumed.get());
        Collapse.done("k1");
        ch.runPendingTasks();
        assertEquals(2, resumed.get());
        assertTrue(Collapse.lead(ctx, "k1", resumed::incrementAndGet));
        Collapse.done("k1");
        Collapse.done("k2");
    }

    @Test
    public void nobodyWaitsForeverForASlowLeader() {
        ch.freezeTime();
        assertTrue(Collapse.lead(ctx, "slow", resumed::incrementAndGet));
        assertFalse(Collapse.lead(ctx, "slow", resumed::incrementAndGet));
        ch.advanceTimeBy(Collapse.WAIT_MS + 1, TimeUnit.MILLISECONDS);
        ch.runScheduledPendingTasks();
        ch.runPendingTasks();
        assertEquals(1, resumed.get());
    }
}
