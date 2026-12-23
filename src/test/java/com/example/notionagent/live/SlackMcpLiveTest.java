package com.example.notionagent.live;

import com.example.notionagent.agent.ChatAgent;
import com.example.notionagent.agent.CombinedTools;
import com.example.notionagent.auth.McpConnection;
import com.example.notionagent.auth.SlackOAuthService;
import com.example.notionagent.auth.Tokens;
import com.example.notionagent.llm.ChatModel;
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
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live tests against the REAL Slack MCP server (https://mcp.slack.com/mcp), plus the agent with
 * real Notion + Slack + Groq. Needs SLACK_CLIENT_ID / SLACK_CLIENT_SECRET in .env (skipped
 * otherwise). Run with: ./mvnw test -Plive -Dtest=SlackMcpLiveTest
 * Read-only: only read tools are called.
 */
@Tag("live")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SlackMcpLiveTest {

    private static Properties props;
    private static SlackOAuthService oauth;
    private static McpConnection slack;

    @BeforeAll
    static void signIn() throws Exception {
        props = LiveLogin.appProperties();
        oauth = LiveLogin.slackOAuth();
        assumeTrue(oauth != null, "SLACK_CLIENT_ID / SLACK_CLIENT_SECRET not set in env or .env");
        slack = LiveLogin.slack(oauth);
    }

    @AfterAll
    static void saveTokens() throws Exception {
        if (slack != null) {
            LiveLogin.save(slack);
            slack.close();
        }
    }

    static List<String> allowlist() {
        return Arrays.stream(props.getProperty("agent.allowed-tools").split(","))
                .map(String::strip).filter(s -> !s.isEmpty()).toList();
    }

    static ChatAgent agent(ChatModel model) {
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

    private static String abbreviate(String s, int max) {
        s = s == null ? "" : s.replaceAll("\\s+", " ");
        return s.length() > max ? s.substring(0, max) + "…" : s;
    }

    @Test
    @Order(1)
    void listsSlackTools() {
        List<McpSchema.Tool> tools = slack.listTools();
        System.out.println("[live] Slack MCP tools (" + tools.size() + "), workspace " + slack.workspaceName() + ":");
        for (McpSchema.Tool t : tools) {
            Object props = t.inputSchema() == null ? null : t.inputSchema().get("properties");
            String params = props instanceof Map<?, ?> m ? m.keySet().toString() : "[]";
            Boolean readOnly = t.annotations() == null ? null : t.annotations().readOnlyHint();
            System.out.printf("[live]   %-36s readOnly=%-5s params=%s%n[live]       %s%n",
                    t.name(), readOnly, params, abbreviate(t.description(), 160));
        }
        assertThat(tools).isNotEmpty();
    }

    @Test
    @Order(2)
    void allowlistOnlyContainsReadOnlySlackTools() {
        ChatAgent agent = agent((s, h, t) -> { throw new UnsupportedOperationException(); });
        List<String> offered = StreamSupport.stream(agent.toolsFor(slack).spliterator(), false)
                .map(t -> t.path("function").path("name").asText()).toList();
        System.out.println("[live] Slack tools the agent may use: " + offered);

        assertThat(offered).as("no Slack tools are allowed in agent.allowed-tools").isNotEmpty();
        for (McpSchema.Tool t : slack.listTools()) {
            if (offered.contains(t.name()) && t.annotations() != null) {
                assertThat(t.annotations().readOnlyHint())
                        .as("Slack marks %s as not read-only, but it is allowed", t.name())
                        .isNotEqualTo(Boolean.FALSE);
            }
        }
    }

    @Test
    @Order(3)
    void searchReturnsResults() {
        McpSchema.Tool search = slack.listTools().stream()
                .filter(t -> t.name().contains("search") && t.inputSchema() != null
                        && t.inputSchema().get("properties") instanceof Map<?, ?> p && p.containsKey("query"))
                .findFirst().orElse(null);
        assumeTrue(search != null, "no Slack search tool with a query parameter");

        McpSchema.CallToolResult r = slack.callTool(search.name(), Map.of("query", "the"));
        System.out.println("[live] " + search.name() + " \"the\": " + abbreviate(text(r), 400));
        assertThat(r.isError()).as(text(r)).isNotEqualTo(Boolean.TRUE);
        assertThat(text(r)).isNotBlank();
    }

    @Test
    @Order(4)
    void expiredAccessTokenIsRefreshedAndStillWorks() throws Exception {
        Tokens current = slack.tokens();
        assumeTrue(current.refreshToken() != null,
                "token rotation is off for this Slack app: access tokens don't expire, nothing to refresh");
        McpConnection expiring = new McpConnection(oauth, current.withExpiry(Instant.now()));
        slack.close();
        slack = expiring;

        slack.listTools();
        LiveLogin.save(slack);

        Tokens after = slack.tokens();
        assertThat(after.accessToken()).isNotEqualTo(current.accessToken());
        assertThat(after.expiresAt()).isAfter(Instant.now().plusSeconds(600));
    }

    @Test
    @Order(5)
    void agentAnswersFromSlackAndNotionWithRealGroq() throws Exception {
        GroqChatModel groq = LiveLogin.chatModel(props);
        assumeTrue(groq != null, "GROQ_API_KEY not set in env or .env (or use LLM=local)");
        String model = props.getProperty("agent.model");

        McpConnection notion = LiveLogin.notion(LiveLogin.notionOAuth());
        try {
            CombinedTools tools = new CombinedTools(List.of(notion, slack), c -> {});
            List<ObjectNode> history = new ArrayList<>();

            String reply = agent(groq).converse(tools, history,
                    new ChatAgent.Workspaces(notion.workspaceName(), Map.of("Slack", slack.workspaceName())),
                    "Search my Slack and tell me about one recent message I can see: who wrote it, "
                            + "in which channel, and what it says.");

            System.out.println("[live] model " + model + " reply:\n" + reply);
            List<String> toolsUsed = history.stream()
                    .filter(m -> m.has("tool_calls"))
                    .flatMap(m -> StreamSupport.stream(m.get("tool_calls").spliterator(), false))
                    .map(c -> c.path("function").path("name").asText())
                    .toList();
            System.out.println("[live] tools used: " + toolsUsed);

            assertThat(toolsUsed).as("the agent should have used a Slack tool")
                    .anyMatch(n -> slack.listTools().stream().anyMatch(t -> t.name().equals(n)));
            assertThat(reply).isNotBlank().doesNotStartWith("I stopped after");
        } finally {
            LiveLogin.save(notion);
            notion.close();
        }
    }
}
