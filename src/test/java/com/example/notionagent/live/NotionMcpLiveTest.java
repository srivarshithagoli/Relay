package com.example.notionagent.live;

import com.example.notionagent.agent.ChatAgent;
import com.example.notionagent.auth.McpConnection;
import com.example.notionagent.auth.NotionOAuthService;
import com.example.notionagent.auth.Tokens;
import com.example.notionagent.llm.GroqChatModel;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.spec.McpSchema;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live tests against the REAL Notion MCP server (https://mcp.notion.com/mcp) and the real Groq API.
 * Run with: ./mvnw test -Plive   (see LiveLogin for the one-time browser sign-in).
 * Read-only: only read tools are called.
 */
@Tag("live")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NotionMcpLiveTest {

    private static NotionOAuthService oauth;
    private static McpConnection conn;
    private static Properties props;

    @BeforeAll
    static void signIn() throws Exception {
        props = LiveLogin.appProperties();
        oauth = LiveLogin.notionOAuth();
        conn = LiveLogin.notion(oauth);
    }

    @AfterAll
    static void saveTokens() throws Exception {
        if (conn != null) {
            LiveLogin.save(conn);
            conn.close();
        }
    }

    static List<String> allowlist() {
        return Arrays.stream(props.getProperty("agent.allowed-tools").split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    /** The agent configured exactly as application.properties configures the app's. */
    static ChatAgent agent(com.example.notionagent.llm.ChatModel model) {
        return new ChatAgent(model,
                Integer.parseInt(props.getProperty("agent.max-tool-rounds")),
                Integer.parseInt(props.getProperty("agent.max-tool-result-chars")),
                allowlist(),
                Integer.parseInt(props.getProperty("agent.max-tool-description-chars", "0")),
                Integer.parseInt(props.getProperty("agent.max-schema-description-chars", "0")),
                Integer.parseInt(props.getProperty("agent.max-request-chars", "0")));
    }

    private static String text(McpSchema.CallToolResult r) {
        return r.content().stream()
                .map(c -> c instanceof McpSchema.TextContent t ? t.text() : "[" + c.type() + "]")
                .collect(Collectors.joining("\n"));
    }

    @Test
    @Order(1)
    void listsNotionToolsAndTheAllowlistMatchesThem() {
        List<McpSchema.Tool> tools = conn.listTools();
        Set<String> names = tools.stream().map(McpSchema.Tool::name).collect(Collectors.toSet());
        System.out.println("[live] Notion MCP tools (" + names.size() + "): " + names.stream().sorted().toList());

        assertThat(names).contains("notion-search", "notion-fetch");
        List<String> missing = allowlist().stream().filter(n -> !names.contains(n)).toList();
        assertThat(missing)
                .as("tools in agent.allowed-tools that Notion no longer offers (they are silently unavailable)")
                .isEmpty();
    }

    @Test
    @Order(2)
    void toolDefinitionsSentToTheModelFitGroqsBudget() {
        ChatAgent agent = agent((sys, h, t) -> { throw new UnsupportedOperationException(); });
        var tools = agent.toolsFor(conn);
        int total = tools.toString().length();
        for (var t : tools) {
            var fn = t.path("function");
            System.out.printf("[live] tool %-30s description=%5d chars, parameters=%5d chars%n",
                    fn.path("name").asText(), fn.path("description").asText().length(),
                    fn.path("parameters").toString().length());
        }
        if (System.getProperty("dumpTools") != null) System.out.println("[live] TOOLS " + tools);
        System.out.println("[live] all tool definitions: " + total + " chars (~" + total / 4 + " tokens)");
        // Groq's free tier allows 8000 tokens/minute; tools must leave room for the conversation.
        assertThat(total / 4).as("approx. tokens used by tool definitions").isLessThan(3500);
    }

    @Test
    @Order(2)
    void getSelfReturnsTheSignedInUser() {
        McpSchema.CallToolResult r = conn.callTool("notion-get-self", Map.of());
        System.out.println("[live] notion-get-self: " + abbreviate(text(r)));
        assertThat(r.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(text(r)).isNotBlank();
    }

    @Test
    @Order(3)
    void searchReturnsResults() {
        McpSchema.CallToolResult r = conn.callTool("notion-search", Map.of("query", "notes"));
        System.out.println("[live] notion-search \"notes\": " + abbreviate(text(r)));
        assertThat(r.isError()).isNotEqualTo(Boolean.TRUE);
        assertThat(text(r)).isNotBlank();
    }

    @Test
    @Order(4)
    void expiredAccessTokenIsRefreshedAndStillWorks() throws Exception {
        Tokens current = conn.tokens();
        // Same tokens, marked as expiring now: the next MCP call must refresh first.
        McpConnection expiring = new McpConnection(oauth, current.withExpiry(Instant.now()));
        conn.close();
        conn = expiring; // the old refresh token is rotated away by the refresh below

        McpSchema.CallToolResult r = conn.callTool("notion-get-self", Map.of());
        LiveLogin.save(conn);

        Tokens after = conn.tokens();
        assertThat(after.accessToken()).isNotEqualTo(current.accessToken());
        assertThat(after.expiresAt()).isAfter(Instant.now().plusSeconds(600));
        assertThat(after.workspaceName()).isEqualTo(current.workspaceName());
        assertThat(r.isError()).isNotEqualTo(Boolean.TRUE);
    }

    @Test
    @Order(5)
    void agentAnswersFromNotionWithRealGroq() {
        GroqChatModel groq = LiveLogin.chatModel(props);
        assumeTrue(groq != null, "GROQ_API_KEY not set in env or .env (or use LLM=local)");
        String model = props.getProperty("agent.model");

        ChatAgent agent = agent(groq);

        List<ObjectNode> history = new ArrayList<>();
        String reply = agent.converse(conn, history, ChatAgent.Workspaces.notionOnly(conn.workspaceName()),
                "What is my name in Notion, and list the titles of up to 3 pages in my workspace.");

        System.out.println("[live] model " + model + " reply:\n" + reply);
        List<String> toolsUsed = history.stream()
                .filter(m -> m.has("tool_calls"))
                .flatMap(m -> java.util.stream.StreamSupport.stream(m.get("tool_calls").spliterator(), false))
                .map(c -> c.path("function").path("name").asText())
                .toList();
        System.out.println("[live] tools used: " + toolsUsed);
        history.stream().filter(m -> "tool".equals(m.path("role").asText()))
                .forEach(m -> assertThat(m.path("content").asText())
                        .as("a tool call failed").doesNotStartWith("Error: Tool not available"));

        assertThat(toolsUsed).as("the agent should have used Notion tools").isNotEmpty();
        assertThat(reply).isNotBlank().doesNotStartWith("I stopped after");
    }

    private static String abbreviate(String s) {
        s = s.replaceAll("\\s+", " ");
        return s.length() > 300 ? s.substring(0, 300) + "…" : s;
    }
}
