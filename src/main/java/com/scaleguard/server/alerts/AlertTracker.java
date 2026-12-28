package com.scaleguard.server.alerts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.utils.JSON;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Turns "what is wrong right now" into messages: one when a problem has lasted long enough, one when it is over, and a
 * reminder a day while it lasts. A problem that comes and goes is one problem until it has been gone for two minutes.
 */
public final class AlertTracker {

    static final long CLEAR_MS = 120_000, REMIND_MS = 86_400_000;

    /** {@code key} is "rule:what"; the problem is reported once it has lasted {@code holdMs}. */
    public record Problem(String key, String title, String detail, long holdMs) {
        String rule() {
            return ruleOf(key);
        }
    }

    /** kind: started, ongoing (the daily reminder) or ended. */
    record Event(String kind, String key, String title, String detail, long since, long ts) {
        String headline() {
            return switch (kind) {
                case "ended" -> "Resolved after " + duration(ts - since) + ": " + title;
                case "ongoing" -> "Still open after " + duration(ts - since) + ": " + title;
                default -> title;
            };
        }

        ObjectNode json() {
            return JSON.object().put("kind", kind).put("type", ruleOf(key)).put("key", key).put("title", title).put("detail", detail).put("since", since).put("ts", ts);
        }
    }

    private static final class Open {
        String title, detail;
        long since, notified;
    }

    private final Map<String, Long> first = new HashMap<>(), last = new HashMap<>();
    private final Map<String, Open> open = new LinkedHashMap<>();

    static String ruleOf(String key) {
        return key.substring(0, key.indexOf(':'));
    }

    /**
     * @param unknown rules that couldn't be checked this time: their problems stay as they are
     * @param off     rules that are switched off: their problems are dropped without a message
     */
    List<Event> step(List<Problem> problems, Set<String> unknown, Set<String> off, long now) {
        List<Event> out = new ArrayList<>();
        for (Problem p : problems) {
            last.put(p.key(), now);
            long since = first.computeIfAbsent(p.key(), k -> now);
            Open o = open.get(p.key());
            if (o == null) {
                if (now - since < p.holdMs()) continue;
                open.put(p.key(), o = new Open());
                o.since = since;
                out.add(new Event("started", p.key(), p.title(), p.detail(), since, now));
            } else if (!p.title().equals(o.title)) {         // it got worse: "expires soon" became "has expired"
                out.add(new Event("started", p.key(), p.title(), p.detail(), o.since, now));
            } else if (now - o.notified >= REMIND_MS) {
                out.add(new Event("ongoing", p.key(), p.title(), p.detail(), o.since, now));
            } else {
                continue;
            }
            o.notified = now;
            o.title = p.title();
            o.detail = p.detail();
        }
        for (Iterator<Map.Entry<String, Long>> it = last.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> e = it.next();
            String key = e.getKey(), rule = ruleOf(key);
            if (unknown.contains(rule)) {
                e.setValue(now);
                continue;
            }
            boolean dropped = off.contains(rule);
            if (!dropped && now - e.getValue() < CLEAR_MS) continue;
            it.remove();
            first.remove(key);
            Open o = open.remove(key);
            if (o != null && !dropped) out.add(new Event("ended", key, o.title, "", o.since, now));
        }
        return out;
    }

    ArrayNode save() {
        ArrayNode a = JSON.array();
        open.forEach((k, o) -> a.addObject().put("key", k).put("title", o.title).put("detail", o.detail).put("since", o.since).put("notified", o.notified));
        return a;
    }

    /** Continues from what was open before a restart or on the previous master, so nothing is announced twice. */
    static AlertTracker restore(JsonNode saved, long now) {
        AlertTracker t = new AlertTracker();
        for (JsonNode n : saved) {
            Open o = new Open();
            o.title = n.path("title").asText();
            o.detail = n.path("detail").asText();
            o.since = n.path("since").asLong();
            o.notified = n.path("notified").asLong();
            String key = n.path("key").asText();
            t.open.put(key, o);
            t.first.put(key, o.since);
            t.last.put(key, now);
        }
        return t;
    }

    static String duration(long ms) {
        long min = Math.max(1, Math.round(ms / 60_000.0));
        if (min < 60) return min + " min";
        if (min < 48 * 60) return min / 60 + " h" + (min % 60 == 0 ? "" : " " + min % 60 + " min");
        return min / 1440 + " days";
    }
}
