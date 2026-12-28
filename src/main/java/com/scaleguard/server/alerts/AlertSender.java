package com.scaleguard.server.alerts;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.cluster.ClusterManager;
import com.scaleguard.utils.JSON;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.Transport;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Properties;

/** Delivers alert messages by webhook (Slack, Discord or any URL taking JSON) or email. */
final class AlertSender {

    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private static final int MAX_TEXT = 1900;   // Discord refuses messages over 2000 characters

    private AlertSender() {}

    static void test(JsonNode channel) throws Exception {
        try {
            send(channel, "Test message", "✅ ScaleGuard: this channel works. Alerts from " + node() + " will arrive here.", List.of());
        } catch (Exception e) {
            throw new IllegalArgumentException("The test message didn't go through: " + explain(e));
        }
    }

    static void send(JsonNode channel, List<AlertTracker.Event> events) throws Exception {
        String subject = events.size() == 1 ? events.get(0).headline() : events.size() + " alerts";
        send(channel, subject, text(events), events);
    }

    /** One message for everything that changed in a round, so an outage of 50 servers isn't 50 messages. */
    static String text(List<AlertTracker.Event> events) {
        List<String> parts = new ArrayList<>();
        int length = 0;
        for (AlertTracker.Event e : events) {
            String icon = "ended".equals(e.kind()) ? "🟢 " : "🔴 ";
            String part = icon + "ScaleGuard: " + e.headline() + (e.detail().isEmpty() ? "" : "\n" + e.detail());
            if (part.length() > 600) part = part.substring(0, 600) + "…";
            if (length + part.length() > MAX_TEXT - 100) {
                parts.add("… and " + (events.size() - parts.size()) + " more. See Alerts in the admin console.");
                break;
            }
            parts.add(part);
            length += part.length() + 2;
        }
        return String.join("\n\n", parts);
    }

    private static void send(JsonNode c, String subject, String text, List<AlertTracker.Event> events) throws Exception {
        if ("email".equals(c.path("type").asText())) mail(c, subject, text);
        else post(AlertSettings.secret(c), text, events);
    }

    private static void post(String url, String text, List<AlertTracker.Event> events) throws Exception {
        ObjectNode body = JSON.object().put("text", text).put("content", text).put("node", node()).put("time", System.currentTimeMillis());
        ArrayNode list = body.putArray("events");
        for (AlertTracker.Event e : events) list.add(e.json());
        HttpResponse<Void> r = HTTP.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(8))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString())).build(),
                HttpResponse.BodyHandlers.discarding());
        if (r.statusCode() >= 300) throw new IllegalStateException("the address answered HTTP " + r.statusCode() + ".");
    }

    private static void mail(JsonNode c, String subject, String text) throws Exception {
        String security = c.path("security").asText(), user = c.path("user").asText("");
        Properties p = new Properties();
        p.put("mail.smtp.host", c.path("host").asText());
        p.put("mail.smtp.port", c.path("port").asText());
        p.put("mail.smtp.auth", String.valueOf(!user.isEmpty()));
        p.put("mail.smtp.starttls.enable", String.valueOf("starttls".equals(security)));
        p.put("mail.smtp.starttls.required", String.valueOf("starttls".equals(security)));
        p.put("mail.smtp.ssl.enable", String.valueOf("ssl".equals(security)));
        p.put("mail.smtp.ssl.checkserveridentity", "true");
        for (String t : List.of("connectiontimeout", "timeout", "writetimeout")) p.put("mail.smtp." + t, "8000");
        MimeMessage m = new MimeMessage(Session.getInstance(p));
        m.setFrom(new InternetAddress(c.path("from").asText()));
        m.setRecipients(Message.RecipientType.TO, InternetAddress.parse(c.path("to").asText()));
        m.setSubject("ScaleGuard: " + subject, "UTF-8");
        m.setText(text + "\n\nSent by ScaleGuard on " + node() + ".", "UTF-8");
        m.setSentDate(new Date());
        if (user.isEmpty()) Transport.send(m);
        else Transport.send(m, user, AlertSettings.secret(c));
    }

    /** A failure in words, without the webhook address, which is a secret. */
    static String explain(Exception e) {
        if (e instanceof AuthenticationFailedException) return "the mail server refused the user name or password. Gmail and some others need an app password.";
        if (e instanceof MessagingException) {
            Throwable t = e;
            while (t.getCause() != null) t = t.getCause();
            return "the mail server said: " + String.valueOf(t.getMessage()).strip();
        }
        if (e instanceof IllegalArgumentException || e instanceof IllegalStateException) return e.getMessage();
        if (e instanceof java.net.http.HttpTimeoutException) return "the address didn't answer in time.";
        return "couldn't connect (" + e.getClass().getSimpleName() + ").";
    }

    static String node() {
        String n = ClusterManager.get().node();
        return n == null ? "this server" : n;
    }
}
