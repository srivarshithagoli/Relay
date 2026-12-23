package com.example.notionagent.live;

import com.example.notionagent.llm.GroqChatModel;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Checks the local model server the "local" profile uses (llama.cpp's llama-server or Ollama):
 * reachable, a big enough context, and tool calling switched on. Run it first when setting up:
 *
 * <pre>LLM=local ./mvnw test -Plive -Dtest=LocalLlmLiveTest</pre>
 *
 * Then the other live tests with the same LLM=local run the agent on the local model.
 */
@Tag("live")
class LocalLlmLiveTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    /** What application-local.properties' limits are made for. */
    private static final int NEEDED_CONTEXT = 16384;

    private static Properties props;
    private static String baseUrl;
    private static boolean reachable;
    private static final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    @BeforeAll
    static void setUp() throws Exception {
        assumeTrue(LiveLogin.localLlm(), "set LLM=local to test the local model");
        props = LiveLogin.appProperties();
        baseUrl = props.getProperty("groq.base-url").replaceAll("/+$", "");
        try {
            reachable = get(baseUrl + "/models").statusCode() == 200;
        } catch (Exception e) {
            reachable = false;
        }
    }

    private static HttpResponse<String> get(String url) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void serverIsRunning() throws Exception {
        HttpResponse<String> r;
        try {
            r = get(baseUrl + "/models");
        } catch (java.net.ConnectException e) {
            throw new AssertionError("Nothing is listening at " + baseUrl + ". Start the model server, e.g.\n"
                    + "  llama-server -hf Qwen/Qwen3-4B-GGUF:Q4_K_M --jinja -c 16384 -ngl 99 --port 8081");
        }
        System.out.println("[live] " + baseUrl + "/models: " + r.body().replaceAll("\\s+", " "));
        assertThat(r.statusCode()).isEqualTo(200);
    }

    /** llama-server reports its context size at /props (Ollama has no such endpoint: skipped). */
    @Test
    void contextIsLargeEnough() throws Exception {
        assumeTrue(reachable, "model server not running (see serverIsRunning)");
        HttpResponse<String> r = get(baseUrl.replaceAll("/v1$", "") + "/props");
        assumeTrue(r.statusCode() == 200, "no /props endpoint (not llama-server): check the context size yourself");
        JsonNode p = JSON.readTree(r.body());
        int nCtx = p.path("default_generation_settings").path("n_ctx").asInt(p.path("n_ctx").asInt(0));
        System.out.println("[live] llama-server context: " + nCtx + " tokens, model " + p.path("model_path").asText("?"));
        assertThat(nCtx).as("context size (llama-server -c): requests with Notion + GitHub tools need about "
                + NEEDED_CONTEXT).isGreaterThanOrEqualTo(NEEDED_CONTEXT);
    }

    /** The model answers with a tool call: fails when llama-server was started without --jinja. */
    @Test
    void modelCallsTools() {
        assumeTrue(reachable, "model server not running (see serverIsRunning)");
        GroqChatModel llm = LiveLogin.chatModel(props);
        ArrayNode tools = JSON.createArrayNode();
        ObjectNode fn = tools.addObject().put("type", "function").putObject("function")
                .put("name", "github_issue_read").put("description", "Get information about a GitHub issue.");
        ObjectNode params = fn.putObject("parameters").put("type", "object");
        ObjectNode p = params.putObject("properties");
        p.putObject("method").put("type", "string").putArray("enum").add("get").add("get_comments");
        p.putObject("owner").put("type", "string");
        p.putObject("repo").put("type", "string");
        p.putObject("issue_number").put("type", "number");
        params.putArray("required").add("method").add("owner").add("repo").add("issue_number");

        ObjectNode user = JSON.createObjectNode().put("role", "user")
                .put("content", "What is issue 7 in the GitHub repository octo-org/app about?");
        long start = System.nanoTime();
        JsonNode res = llm.complete("You answer questions about GitHub using the tools.", List.of(user), tools);
        long ms = (System.nanoTime() - start) / 1_000_000;

        JsonNode msg = res.path("choices").path(0).path("message");
        System.out.println("[live] " + ms + " ms, usage " + res.path("usage") + "\n[live] message: " + msg);
        JsonNode calls = msg.path("tool_calls");
        assertThat(calls.isArray() && !calls.isEmpty())
                .as("the model answered without a tool call; start llama-server with --jinja (and use a model trained for tool use)")
                .isTrue();
        JsonNode call = calls.get(0).path("function");
        assertThat(call.path("name").asText()).isEqualTo("github_issue_read");
        assertThat(call.path("arguments").asText()).contains("octo-org").contains("7");
    }
}
