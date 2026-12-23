package com.example.notionagent.llm;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

/** Groq's OpenAI-compatible chat completions API. */
@Component
public class GroqChatModel implements ChatModel {

    private static final Logger log = LoggerFactory.getLogger(GroqChatModel.class);
    private static final int MAX_RETRIES = 6;
    private static final int MAX_TOOL_USE_RETRIES = 2;
    private static final double MAX_WAIT_SECONDS = 60;

    private final RestClient http;
    private final ObjectMapper json = new ObjectMapper();
    private final String model;
    private final int maxTokens;
    /** One or more API keys; requests use the current one and move on when it is rate limited. */
    private final List<String> apiKeys;
    private final AtomicInteger currentKey = new AtomicInteger();

    /**
     * @param apiKeys one Groq API key, or several separated by commas: when Groq rate-limits the
     *                key in use (per minute or per day), the next one is used, and the app only
     *                waits once every key is limited
     */
    public GroqChatModel(@Value("${groq.api-key}") String apiKeys,
                         @Value("${groq.base-url}") String baseUrl,
                         @Value("${agent.model}") String model,
                         @Value("${agent.max-tokens}") int maxTokens) {
        this.apiKeys = apiKeys == null ? List.of() : Arrays.stream(apiKeys.split(","))
                .map(k -> k.strip().replaceAll("^[\"']|[\"']$", ""))
                .filter(k -> !k.isEmpty())
                .distinct()
                .toList();
        if (this.apiKeys.isEmpty()) {
            throw new IllegalStateException("GROQ_API_KEY is not set. Add it to .env (https://console.groq.com/keys)");
        }
        this.model = model;
        this.maxTokens = maxTokens;
        this.http = RestClient.builder()
                .baseUrl(baseUrl)
                .defaultHeader(HttpHeaders.CONTENT_TYPE, MediaType.APPLICATION_JSON_VALUE)
                .build();
        if (this.apiKeys.size() > 1) log.info("Groq: {} API keys, rotated when one is rate limited", this.apiKeys.size());
    }

    /** How many API keys are configured. */
    public int keyCount() {
        return apiKeys.size();
    }

    /**
     * Posts a completion. When Groq answers 429 (rate limit: on the free tier 8000 tokens per
     * minute and a daily request cap) or 401 (bad key), switches to the next API key; once every
     * key has been tried, waits as long as Groq's retry-after header says (up to a cap) and goes on.
     */
    private String postWithRetry(String body) {
        int toolUseRetries = 0;
        int waits = 0;
        int keysTried = 1; // keys tried since the last wait, counting the current one
        while (true) {
            int k = currentKey.get();
            try {
                return http.post().uri("/chat/completions")
                        .header(HttpHeaders.AUTHORIZATION, "Bearer " + apiKeys.get(k))
                        .body(body).retrieve().body(String.class);
            } catch (HttpClientErrorException.BadRequest e) {
                // Groq validates the model's tool call against the schema; a fresh sample usually passes.
                if (toolUseRetries++ >= MAX_TOOL_USE_RETRIES || !e.getResponseBodyAsString().contains("tool_use_failed")) throw e;
                log.info("Groq rejected a malformed tool call from the model; retrying");
            } catch (HttpClientErrorException.Unauthorized e) {
                log.warn("Groq rejected API key {} of {} (401)", k + 1, apiKeys.size()); // never log the key
                if (keysTried >= apiKeys.size()) throw e;
                switchKey(k);
                keysTried++;
            } catch (HttpClientErrorException.TooManyRequests e) {
                if (keysTried < apiKeys.size()) {
                    int next = switchKey(k);
                    keysTried++;
                    log.info("Groq rate limit reached on API key {} of {}; switching to key {}", k + 1, apiKeys.size(), next + 1);
                    continue;
                }
                if (waits >= MAX_RETRIES) throw e;
                Duration wait = retryAfter(e, waits++);
                keysTried = 1;
                log.info("Groq rate limit reached{}; retrying in {} s",
                        apiKeys.size() > 1 ? " on every API key" : "", wait.toSeconds());
                try {
                    Thread.sleep(wait);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** Moves from key k to the next one (unless another request already moved on) and returns it. */
    private int switchKey(int k) {
        int next = (k + 1) % apiKeys.size();
        currentKey.compareAndSet(k, next);
        return currentKey.get();
    }

    private static Duration retryAfter(HttpClientErrorException e, int attempt) {
        String header = e.getResponseHeaders() == null ? null : e.getResponseHeaders().getFirst("retry-after");
        double seconds = 2.0 * (attempt + 1);
        if (header != null) {
            try {
                seconds = Double.parseDouble(header.strip());
            } catch (NumberFormatException ignored) {
                // keep the default backoff
            }
        }
        return Duration.ofMillis((long) (Math.min(Math.max(seconds, 0.5), MAX_WAIT_SECONDS) * 1000) + 250);
    }

    @Override
    public JsonNode complete(String systemPrompt, List<ObjectNode> history, ArrayNode tools) {
        ObjectNode body = json.createObjectNode();
        body.put("model", model);
        body.put("max_completion_tokens", maxTokens);
        if (tools != null && !tools.isEmpty()) {
            body.put("tool_choice", "auto");
            body.set("tools", tools);
        }
        ArrayNode messages = body.putArray("messages");
        messages.addObject().put("role", "system").put("content", systemPrompt);
        history.forEach(messages::add);

        String request = body.toString();
        String res = postWithRetry(request);
        try {
            JsonNode parsed = json.readTree(res);
            JsonNode usage = parsed.path("usage");
            if (usage.has("prompt_tokens")) {
                // Real token counts, to tune agent.max-request-chars (a chars-based estimate).
                log.info("groq request: {} chars -> {} prompt tokens, {} completion tokens",
                        request.length(), usage.path("prompt_tokens").asInt(), usage.path("completion_tokens").asInt());
            }
            return parsed;
        } catch (Exception e) {
            throw new IllegalStateException("Could not parse Groq response", e);
        }
    }
}
