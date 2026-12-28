package com.scaleguard.server.assistant;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.scaleguard.server.db.SystemProperty;
import com.scaleguard.server.db.SystemPropertyDB;
import com.scaleguard.server.http.auth.AuthUtils;
import com.scaleguard.server.http.utils.AppProperties;
import com.scaleguard.server.security.oauth.Secrets;
import com.scaleguard.utils.JSON;
import dev.langchain4j.http.client.jdk.JdkHttpClient;
import dev.langchain4j.model.anthropic.AnthropicChatModel;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.googleai.GoogleAiGeminiChatModel;
import dev.langchain4j.model.openai.OpenAiResponsesChatModel;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Which AI provider and model the assistant uses, and the admin's API keys. Kept as one system property so every
 * cluster node has it; the keys in it are encrypted and never leave the server.
 */
public final class AssistantSettings {

    public static final String PROPERTY = "assistant.settings";
    static final long DEFAULT_DAILY_TOKENS = 2_000_000;
    static final int MAX_OUTPUT_TOKENS = 16_000;
    /** Claude models whose refusals the API can retry on another Claude model. */
    private static final String FALLBACK_MODELS = "claude-(fable-5.*|mythos-5-[12]|opus-5.*|sonnet-5-[56])";

    enum Provider {
        ANTHROPIC("Claude", "claude-opus-5-6"), OPENAI("ChatGPT", "gpt-6.2-sol"), GEMINI("Gemini", "gemini-helium");

        final String label, defaultModel;

        Provider(String label, String defaultModel) {
            this.label = label;
            this.defaultModel = defaultModel;
        }

        static Provider of(String name) {
            for (Provider p : values()) if (p.name().equalsIgnoreCase(name)) return p;
            throw new IllegalArgumentException("provider must be anthropic, openai or gemini.");
        }

        String id() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private static final Map<String, String> DECRYPTED = new ConcurrentHashMap<>();   // deriving the key is slow on purpose

    private AssistantSettings() {}

    static ObjectNode read() throws Exception {
        List<SystemProperty> rows = SystemPropertyDB.getInstance().readItems("id", List.of(PROPERTY));
        return rows.isEmpty() ? JSON.object() : (ObjectNode) JSON.parse(rows.get(0).getValue());
    }

    static Provider provider(JsonNode s) {
        return Provider.of(s.path("provider").asText("anthropic"));
    }

    static String model(JsonNode s) {
        return s.path("model").asText(provider(s).defaultModel);
    }

    static boolean configured(JsonNode s) {
        return s.path("keys").has(provider(s).id());
    }

    static long dailyTokens(JsonNode s) {
        return s.path("dailyTokenLimit").asLong(DEFAULT_DAILY_TOKENS);
    }

    /** What the admin UI may see: which keys exist and how they end, never the keys. */
    static ObjectNode view(JsonNode s) throws Exception {
        ObjectNode out = JSON.object();
        out.put("configured", configured(s)).put("provider", provider(s).id()).put("model", model(s))
                .put("dailyTokenLimit", dailyTokens(s)).put("usedToday", AssistantLog.tokensToday());
        ObjectNode providers = out.putObject("providers");
        for (Provider p : Provider.values()) {
            providers.putObject(p.id()).put("label", p.label).put("defaultModel", p.defaultModel)
                    .put("keyHint", s.path("keys").path(p.id()).path("hint").asText(null));
        }
        return out;
    }

    /** {@code {"provider","model"?,"apiKey"?,"dailyTokenLimit"?}} or {@code {"removeKey":"openai"}}. Tries the key before saving it. */
    static ObjectNode save(JsonNode in) throws Exception {
        ObjectNode s = read();
        ObjectNode keys = s.withObjectProperty("keys");
        if (in.hasNonNull("removeKey")) {
            keys.remove(Provider.of(in.get("removeKey").asText()).id());
        } else {
            Provider p = Provider.of(in.path("provider").asText(provider(s).id()));
            String model = in.path("model").asText("").trim();
            if (model.isEmpty()) model = p.defaultModel;
            if (!model.matches("[A-Za-z0-9._:-]{1,100}")) throw new IllegalArgumentException("That isn't a model name.");
            String key = in.path("apiKey").asText("").trim();
            if (key.isEmpty() && !keys.has(p.id())) throw new IllegalArgumentException("Enter your " + p.label + " API key.");
            if (!key.isEmpty() && !key.matches("[\\x21-\\x7e]{8,500}")) throw new IllegalArgumentException("That doesn't look like an API key.");
            long limit = in.path("dailyTokenLimit").asLong(dailyTokens(s));
            if (limit < 10_000 || limit > 10_000_000_000L) throw new IllegalArgumentException("The daily limit must be at least 10,000 tokens.");
            boolean changed = !key.isEmpty() || p != provider(s) || !model.equals(model(s));
            if (changed) {
                String use = key.isEmpty() ? decrypt(keys.path(p.id()).path("key").asText()) : key;
                try {
                    replay(p, null).model(model, use).chat("Reply with OK.");
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException(Assistant.explain(e, p, model));
                }
            }
            s.put("provider", p.id()).put("model", model).put("dailyTokenLimit", limit);
            if (!key.isEmpty()) keys.putObject(p.id()).put("key", encrypt(key)).put("hint", Secrets.hint(key));
        }
        SystemProperty row = new SystemProperty();
        row.setId(PROPERTY);
        row.setName(PROPERTY);
        row.setGroupname("assistant");
        row.setValue(s.toString());
        row.setMts(System.currentTimeMillis());
        row.setUts(row.getMts());
        SystemPropertyDB.getInstance().save(List.of(row));
        return view(s);
    }

    static String key(JsonNode s, Provider p) throws Exception {
        String stored = s.path("keys").path(p.id()).path("key").asText();
        if (stored.isEmpty()) throw new IllegalArgumentException("The " + p.label + " key was removed. Add it again, or start a new chat.");
        return decrypt(stored);
    }

    // ------------------------------------------------------------------ the model

    /** A provider connection that replays history exactly. */
    record Connection(Provider provider, ExactReplay http) {

        ChatModel model(String name, String key) {
            return model(name, key, MAX_OUTPUT_TOKENS);
        }

        ChatModel model(String name, String key, int maxOutput) {
            String base = AppProperties.get("scaleguard.assistant.baseUrl").trim();   // a company gateway in front of the provider
            String url = base.isEmpty() ? null : base;
            return switch (provider) {
                case ANTHROPIC -> {
                    var b = AnthropicChatModel.builder().httpClientBuilder(http.asBuilder()).baseUrl(url).apiKey(key).modelName(name)
                            .maxTokens(maxOutput).maxRetries(1).cacheAutomatically(true).returnThinking(true).sendThinking(true);
                    if (name.matches(FALLBACK_MODELS)) b.beta("server-side-fallback-2026-07-01").customParameters(Map.of("fallbacks", "default"));
                    yield b.build();
                }
                case OPENAI -> OpenAiResponsesChatModel.builder().httpClientBuilder(http.asBuilder()).baseUrl(url).apiKey(key).modelName(name)
                        .maxOutputTokens(maxOutput).store(false).include(List.of("reasoning.encrypted_content")).strictTools(false).build();
                case GEMINI -> GoogleAiGeminiChatModel.builder().httpClientBuilder(http.asBuilder()).baseUrl(url).apiKey(key).modelName(name)
                        .maxOutputTokens(maxOutput).maxRetries(1).returnThinking(true).sendThinking(true).build();
            };
        }
    }

    static Connection replay(Provider p, dev.langchain4j.http.client.HttpClient http) {
        if (http == null) {
            http = JdkHttpClient.builder().connectTimeout(Duration.ofSeconds(15)).readTimeout(Duration.ofMinutes(4)).build();
        }
        return new Connection(p, new ExactReplay(http, p));
    }

    // ------------------------------------------------------------------ encryption

    public static String encrypt(String plain) throws Exception {
        byte[] salt = new byte[16], iv = new byte[12];
        SecureRandom rng = new SecureRandom();
        rng.nextBytes(salt);
        rng.nextBytes(iv);
        byte[] sealed = cipher(Cipher.ENCRYPT_MODE, salt, iv).doFinal(plain.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(ByteBuffer.allocate(28 + sealed.length).put(salt).put(iv).put(sealed).array());
    }

    public static String decrypt(String stored) throws Exception {
        String known = DECRYPTED.get(stored);
        if (known != null) return known;
        ByteBuffer b = ByteBuffer.wrap(Base64.getDecoder().decode(stored));
        byte[] salt = new byte[16], iv = new byte[12];
        b.get(salt).get(iv);
        byte[] sealed = new byte[b.remaining()];
        b.get(sealed);
        try {
            String plain = new String(cipher(Cipher.DECRYPT_MODE, salt, iv).doFinal(sealed), StandardCharsets.UTF_8);
            DECRYPTED.put(stored, plain);
            return plain;
        } catch (javax.crypto.AEADBadTagException e) {
            throw new IllegalArgumentException("The saved AI key can't be read, because the admin password has changed since. Enter the key again in the assistant's settings.");
        }
    }

    private static Cipher cipher(int mode, byte[] salt, byte[] iv) throws Exception {
        char[] secret = HexFormat.of().formatHex(AuthUtils.derivedKey("assistant-api-key")).toCharArray();
        byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(new PBEKeySpec(secret, salt, 600_000, 256)).getEncoded();
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(128, iv));
        return c;
    }
}
