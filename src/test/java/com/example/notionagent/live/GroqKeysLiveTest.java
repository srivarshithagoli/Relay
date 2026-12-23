package com.example.notionagent.live;

import com.example.notionagent.llm.GroqChatModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * GROQ_API_KEY (one key or several, comma-separated) against the REAL Groq API.
 * Run with: ./mvnw test -Plive -Dtest=GroqKeysLiveTest
 */
@Tag("live")
class GroqKeysLiveTest {

    private static final String BASE = "https://api.groq.com/openai/v1";

    private static List<String> keys() {
        String raw = LiveLogin.env("GROQ_API_KEY", "");
        List<String> keys = Arrays.stream(raw.split(",")).map(String::strip).filter(k -> !k.isEmpty()).toList();
        assumeTrue(!keys.isEmpty() && !keys.getFirst().startsWith("gsk_your"), "GROQ_API_KEY not set in env or .env");
        return keys;
    }

    /** Each key is accepted by Groq (GET /models: no chat request is used up). */
    @Test
    void everyConfiguredKeyIsValid() throws Exception {
        List<String> keys = keys();
        HttpClient http = HttpClient.newHttpClient();
        for (int i = 0; i < keys.size(); i++) {
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(BASE + "/models"))
                    .header("Authorization", "Bearer " + keys.get(i)).GET().build(), HttpResponse.BodyHandlers.ofString());
            System.out.println("[live] Groq key " + (i + 1) + " of " + keys.size() + ": HTTP " + r.statusCode());
            assertThat(r.statusCode()).as("Groq key %d of %d (in GROQ_API_KEY order)", i + 1, keys.size()).isEqualTo(200);
        }
    }

    /** A rejected key is skipped: the request goes through on the next key (one small chat request). */
    @Test
    void rejectedKeyIsSkippedForTheNextOne() {
        List<String> keys = keys();
        String model = LiveLogin.env("GROQ_MODEL", "openai/gpt-oss-120b");
        GroqChatModel groq = new GroqChatModel("gsk_not_a_real_key," + String.join(",", keys), BASE, model, 200);
        assertThat(groq.keyCount()).isEqualTo(keys.size() + 1);

        ObjectNode user = new ObjectMapper().createObjectNode().put("role", "user").put("content", "Reply with the word: pong");
        JsonNode res = groq.complete("You are a test.", List.of(user), null);
        String reply = res.path("choices").path(0).path("message").path("content").asText();
        System.out.println("[live] reply after skipping the bad key: " + reply);
        assertThat(res.path("choices")).isNotEmpty();
    }
}
