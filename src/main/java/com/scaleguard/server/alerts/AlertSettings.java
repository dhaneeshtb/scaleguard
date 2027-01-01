package com.scaleguard.server.alerts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.assistant.AssistantSettings;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import com.scaleguard.utils.JSON;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Where alerts go (channels) and what raises them (rules), kept as one system property so every cluster node has them.
 * Webhook addresses and mail passwords are encrypted and never returned. Without a channel, nothing is checked or sent.
 */
public final class AlertSettings {

    static final String PROPERTY = "alerts.settings", STATE = "alerts.state";
    private static final int MAX_CHANNELS = 10;

    /** A rule's threshold: field name, default, lowest and highest value. Null = on or off only. */
    record Limit(String field, int def, int min, int max) {}

    static final Map<String, Limit> RULES = new LinkedHashMap<>();
    static {
        RULES.put("server", null);
        RULES.put("pressure", new Limit("percent", 90, 50, 100));
        RULES.put("certificate", new Limit("days", 14, 1, 60));
        RULES.put("errors", new Limit("percent", 10, 1, 100));
        RULES.put("slo", null);
        RULES.put("attack", new Limit("blocked", 500, 10, 1_000_000));
        RULES.put("signin", new Limit("failures", 5, 1, 1000));
        RULES.put("node", null);
        RULES.put("agent", null);
        RULES.put("undo", null);
    }

    private AlertSettings() {}

    static ObjectNode read(String property) throws Exception {
        List<SystemProperty> rows = SystemPropertyDB.getInstance().readItems("id", List.of(property));
        return rows.isEmpty() ? JSON.object() : (ObjectNode) JSON.parse(rows.get(0).getValue());
    }

    static void write(String property, JsonNode value) throws Exception {
        SystemProperty row = new SystemProperty();
        row.setId(property);
        row.setName(property);
        row.setGroupname("alerts");
        row.setValue(value.toString());
        row.setMts(System.currentTimeMillis());
        row.setUts(row.getMts());
        SystemPropertyDB.getInstance().save(List.of(row));
    }

    public static boolean hasChannel() throws Exception {
        return !read(PROPERTY).path("channels").isEmpty();
    }

    static boolean on(JsonNode s, String rule) {
        return s.path("rules").path(rule).path("on").asBoolean(true);
    }

    static int limit(JsonNode s, String rule) {
        Limit l = RULES.get(rule);
        return s.path("rules").path(rule).path(l.field()).asInt(l.def());
    }

    /** What the admin UI may see: the end of a secret, never the secret. */
    static ObjectNode view(JsonNode s) {
        ObjectNode out = JSON.object();
        ArrayNode channels = out.putArray("channels");
        for (JsonNode c : s.path("channels")) channels.add(((ObjectNode) c.deepCopy()).without("secret"));
        ObjectNode rules = out.putObject("rules");
        RULES.forEach((name, l) -> {
            ObjectNode r = rules.putObject(name).put("on", on(s, name));
            if (l != null) r.put(l.field(), limit(s, name));
        });
        return out;
    }

    static synchronized void saveRules(JsonNode in) throws Exception {
        ObjectNode s = read(PROPERTY);
        ObjectNode rules = s.withObjectProperty("rules");
        for (var e : in.properties()) {
            if (!RULES.containsKey(e.getKey())) throw new IllegalArgumentException("Unknown alert: " + e.getKey());
            Limit l = RULES.get(e.getKey());
            ObjectNode r = rules.withObjectProperty(e.getKey());
            if (e.getValue().has("on")) r.put("on", e.getValue().get("on").asBoolean());
            if (l != null && e.getValue().has(l.field())) {
                int v = e.getValue().get(l.field()).asInt(-1);
                if (v < l.min() || v > l.max()) throw new IllegalArgumentException("The limit must be between " + l.min() + " and " + l.max() + ".");
                r.put(l.field(), v);
            }
        }
        write(PROPERTY, s);
    }

    /** Checks the channel, sends a test message through it, and saves it only if that worked. */
    static void saveChannel(JsonNode in) throws Exception {
        String id = in.path("id").asText("");
        ObjectNode old = id.isEmpty() ? null : channel(read(PROPERTY), id);
        ObjectNode c = check(in, old);
        c.put("id", old == null ? UUID.randomUUID().toString() : id);
        AlertSender.test(c);
        synchronized (AlertSettings.class) {
            ObjectNode s = read(PROPERTY);
            ArrayNode channels = s.withArrayProperty("channels");
            for (int i = channels.size() - 1; i >= 0; i--) if (c.get("id").equals(channels.get(i).get("id"))) channels.remove(i);
            if (channels.size() >= MAX_CHANNELS) throw new IllegalArgumentException("There can be at most " + MAX_CHANNELS + " channels.");
            channels.add(c);
            write(PROPERTY, s);
        }
    }

    static synchronized void removeChannel(String id) throws Exception {
        ObjectNode s = read(PROPERTY);
        channel(s, id);
        ArrayNode channels = s.withArrayProperty("channels");
        for (int i = channels.size() - 1; i >= 0; i--) if (id.equals(channels.get(i).path("id").asText())) channels.remove(i);
        write(PROPERTY, s);
    }

    static ObjectNode channel(JsonNode s, String id) {
        for (JsonNode c : s.path("channels")) if (id.equals(c.path("id").asText())) return (ObjectNode) c;
        throw new IllegalArgumentException("That channel no longer exists.");
    }

    /** A valid channel from what the admin entered; a secret left empty is kept from {@code old}. */
    static ObjectNode check(JsonNode in, JsonNode old) throws Exception {
        String type = in.path("type").asText(), secret = in.path("secret").asText("").trim();
        String name = in.path("name").asText("").trim();
        if (name.isEmpty() || name.length() > 60) throw new IllegalArgumentException("Give the channel a name of up to 60 characters.");
        if (old != null && !type.equals(old.path("type").asText())) throw new IllegalArgumentException("A channel's type can't change. Add a new one.");
        ObjectNode c = JSON.object().put("type", type).put("name", name);
        if ("webhook".equals(type)) {
            if (secret.isEmpty()) {
                if (old == null) throw new IllegalArgumentException("Enter the webhook address.");
                c.set("secret", old.get("secret"));
                c.set("hint", old.get("hint"));
                return c;
            }
            URI u;
            try {
                u = URI.create(secret);
            } catch (IllegalArgumentException e) {
                u = null;
            }
            if (u == null || u.getHost() == null || !String.valueOf(u.getScheme()).matches("(?i)https?") || secret.length() > 2000)
                throw new IllegalArgumentException("The webhook address must start with https:// or http://.");
            return c.put("secret", AssistantSettings.encrypt(secret)).put("hint", u.getHost());
        }
        if (!"email".equals(type)) throw new IllegalArgumentException("type must be webhook or email.");
        String host = in.path("host").asText("").trim(), user = in.path("user").asText("").trim(), security = in.path("security").asText("starttls");
        int port = in.path("port").asInt(587);
        if (!host.matches("[A-Za-z0-9.:_-]{1,253}")) throw new IllegalArgumentException("Enter the mail server's name, such as smtp.gmail.com.");
        if (port < 1 || port > 65_535) throw new IllegalArgumentException("The port must be between 1 and 65535.");
        if (!List.of("starttls", "ssl", "none").contains(security)) throw new IllegalArgumentException("security must be starttls, ssl or none.");
        String from = addresses(in.path("from").asText(""), 1, "Enter one address the mail comes from.");
        String to = addresses(in.path("to").asText(""), 20, "Enter 1 to 20 addresses to send to, separated by commas.");
        c.put("host", host).put("port", port).put("security", security).put("from", from).put("to", to).put("user", user);
        if (user.isEmpty()) return c;
        if ("none".equals(security)) throw new IllegalArgumentException("A password is only sent over an encrypted connection: choose STARTTLS or SSL.");
        if (!secret.isEmpty()) return c.put("secret", AssistantSettings.encrypt(secret));
        // a saved password goes only to the server it was entered for
        if (old == null || !old.has("secret") || !host.equalsIgnoreCase(old.path("host").asText()) || !user.equals(old.path("user").asText()))
            throw new IllegalArgumentException("Enter the mail password.");
        c.set("secret", old.get("secret"));
        return c;
    }

    private static String addresses(String s, int max, String problem) {
        try {
            InternetAddress[] a = InternetAddress.parse(s.trim(), true);
            for (InternetAddress x : a) x.validate();
            if (a.length < 1 || a.length > max) throw new IllegalArgumentException(problem);
            return InternetAddress.toString(a);
        } catch (AddressException e) {
            throw new IllegalArgumentException(problem);
        }
    }

    static String secret(JsonNode channel) throws Exception {
        try {
            return AssistantSettings.decrypt(channel.path("secret").asText());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("The saved " + ("email".equals(channel.path("type").asText()) ? "password" : "address")
                    + " can't be read, because the admin password has changed since. Edit the channel and enter it again.");
        }
    }
}
