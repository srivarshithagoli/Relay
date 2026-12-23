package com.example.notionagent.live;

import com.example.notionagent.agent.ChatAgent;
import com.example.notionagent.agent.CombinedTools;
import com.example.notionagent.auth.GitHubOAuthService;
import com.example.notionagent.auth.McpConnection;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live tests against the REAL GitHub remote MCP server (read-only endpoint, the app's toolsets),
 * plus the agent with real Notion + GitHub + Groq. Nothing is faked and nothing is written.
 *
 * <p>Sign-in, either:
 * <ul>
 *   <li>GITHUB_TOKEN=a personal access token (classic or fine-grained, read access is enough):
 *       no browser, nothing saved; or</li>
 *   <li>GITHUB_CLIENT_ID / GITHUB_CLIENT_SECRET of the app's OAuth App: the first run opens the
 *       browser (redirect to https://localhost:8443, so stop the app), later runs reuse
 *       data/live-test-github-tokens.json.</li>
 * </ul>
 * Skipped when neither is set. Issues and pull requests are read from GITHUB_TEST_REPO
 * (default github/github-mcp-server, public, with plenty of both).
 *
 * <p>Run with: ./mvnw test -Plive -Dtest=GitHubMcpLiveTest
 */
@Tag("live")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GitHubMcpLiveTest {

    private static final Pattern NUMBER = Pattern.compile("\"number\"\\s*:\\s*(\\d+)");

    private static Properties props;
    private static GitHubOAuthService oauth;
    private static McpConnection github;
    private static String owner;
    private static String repo;

    @BeforeAll
    static void signIn() throws Exception {
        props = LiveLogin.appProperties();
        oauth = LiveLogin.githubOAuth();
        assumeTrue(oauth != null, "set GITHUB_TOKEN, or GITHUB_CLIENT_ID and GITHUB_CLIENT_SECRET, in env or .env");
        github = LiveLogin.github(oauth);
        String[] r = LiveLogin.env("GITHUB_TEST_REPO", "github/github-mcp-server").split("/", 2);
        owner = r[0];
        repo = r[1];
        System.out.println("[live] GitHub user " + github.workspaceName() + ", toolsets [" + oauth.toolsets()
                + "], test repository " + owner + "/" + repo);
    }

    @AfterAll
    static void saveTokens() throws Exception {
        if (github != null) {
            LiveLogin.save(github);
            github.close();
        }
    }

    // ------------------------------------------------------------------ helpers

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

    private static McpSchema.Tool tool(String name) {
        return github.listTools().stream().filter(t -> t.name().equals(name)).findFirst().orElse(null);
    }

    private static Set<String> params(McpSchema.Tool t) {
        Object p = t == null || t.inputSchema() == null ? null : t.inputSchema().get("properties");
        return p instanceof Map<?, ?> m ? m.keySet().stream().map(String::valueOf).collect(Collectors.toSet()) : Set.of();
    }

    /**
     * Arguments for a tool: owner and repo, plus the given extras. An extra whose key is a list
     * like "issue_number|issueNumber" uses whichever name the tool's schema has (GitHub has
     * renamed parameters between versions); optional extras the tool doesn't know are left out.
     */
    private static Map<String, Object> args(McpSchema.Tool t, Object... extras) {
        Set<String> known = params(t);
        Map<String, Object> a = new LinkedHashMap<>();
        if (known.contains("owner")) a.put("owner", owner);
        if (known.contains("repo")) a.put("repo", repo);
        for (int i = 0; i < extras.length; i += 2) {
            for (String key : ((String) extras[i]).split("\\|")) {
                if (known.contains(key)) {
                    a.put(key, extras[i + 1]);
                    break;
                }
            }
        }
        return a;
    }

    /** Calls a GitHub tool, prints the start of the result and fails on an error result. */
    private static String call(String name, Map<String, Object> args) {
        McpSchema.CallToolResult r = github.callTool(name, args);
        String text = text(r);
        System.out.println("[live] " + name + " " + args + ": " + abbreviate(text, 400));
        assertThat(r.isError()).as("%s returned an error: %s", name, text).isNotEqualTo(Boolean.TRUE);
        assertThat(text).as("%s returned nothing", name).isNotBlank();
        return text;
    }

    private static int firstNumber(String json) {
        Matcher m = NUMBER.matcher(json);
        assertThat(m.find()).as("no \"number\" in: %s", abbreviate(json, 300)).isTrue();
        return Integer.parseInt(m.group(1));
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

    private static List<String> toolsUsed(List<ObjectNode> history) {
        return history.stream()
                .filter(m -> m.has("tool_calls"))
                .flatMap(m -> StreamSupport.stream(m.get("tool_calls").spliterator(), false))
                .map(c -> c.path("function").path("name").asText())
                .toList();
    }

    // ------------------------------------------------------------------ tools offered

    @Test
    @Order(1)
    void listsOnlyReadOnlyToolsFromTheConfiguredToolsets() {
        List<McpSchema.Tool> tools = github.listTools();
        System.out.println("[live] GitHub MCP tools (" + tools.size() + "):");
        for (McpSchema.Tool t : tools) {
            Boolean readOnly = t.annotations() == null ? null : t.annotations().readOnlyHint();
            System.out.printf("[live]   %-40s readOnly=%-5s params=%s%n", t.name(), readOnly, params(t));
        }
        assertThat(tools).isNotEmpty();
        assertThat(tools).allMatch(t -> t.name().startsWith("github_"), "every tool gets the github_ prefix");
        assertThat(tools).filteredOn(t -> t.annotations() != null && Boolean.FALSE.equals(t.annotations().readOnlyHint()))
                .as("GitHub tools marked as not read-only").isEmpty();
        assertThat(tools).extracting(McpSchema.Tool::name)
                .as("read-only mode must hide write tools")
                .doesNotContain("github_issue_write", "github_create_pull_request", "github_merge_pull_request",
                        "github_add_issue_comment", "github_create_or_update_file", "github_push_files");
        // Tools outside GitHub's default toolsets prove that X-MCP-Toolsets reached the server.
        if (oauth.toolsets().contains("actions")) {
            assertThat(tools).extracting(McpSchema.Tool::name).as("actions toolset (X-MCP-Toolsets)")
                    .anyMatch(n -> n.startsWith("github_actions_") || n.contains("workflow"));
        }
    }

    @Test
    @Order(2)
    void allowlistMatchesTheToolsGitHubOffers() {
        Set<String> offered = github.listTools().stream().map(McpSchema.Tool::name).collect(Collectors.toSet());
        List<String> allowedGitHub = allowlist().stream().filter(n -> n.startsWith("github_")).toList();
        List<String> missing = allowedGitHub.stream().filter(n -> !n.endsWith("*") && !offered.contains(n)).toList();
        List<String> notAllowed = offered.stream().filter(n -> !allowedGitHub.contains(n)).sorted().toList();
        System.out.println("[live] GitHub tools offered but not in agent.allowed-tools: " + notAllowed);

        assertThat(missing)
                .as("tools in agent.allowed-tools that GitHub no longer offers (renamed? toolset missing?)")
                .isEmpty();
        assertThat(allowedGitHub).as("the agent must be able to read issues and pull requests")
                .contains("github_issue_read", "github_search_issues", "github_pull_request_read", "github_search_pull_requests");

        ChatAgent agent = agent((s, h, t) -> { throw new UnsupportedOperationException(); });
        var defs = agent.toolsFor(github);
        for (var d : defs) {
            var fn = d.path("function");
            System.out.printf("[live] tool %-36s ~%4d tokens (description %4d chars, parameters %5d chars)%n",
                    fn.path("name").asText(), d.toString().length() / 4,
                    fn.path("description").asText().length(), fn.path("parameters").toString().length());
        }
        System.out.println("[live] GitHub tool definitions sent to the model: " + defs.size() + " tools, ~"
                + defs.toString().length() / 4 + " tokens");
        assertThat(defs).isNotEmpty();
        // Groq's free tier: 8000 tokens per request, shared with Notion's tools and the chat.
        assertThat(defs.toString().length() / 4).as("approx. tokens used by GitHub tool definitions").isLessThan(3000);
    }

    @Test
    @Order(3)
    void writeToolsAreRefusedWithoutReachingGitHub() {
        assertThatThrownBy(() -> github.callTool("github_issue_write",
                Map.of("method", "create", "owner", owner, "repo", repo, "title", "must not be created")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("read-only");
    }

    // ------------------------------------------------------------------ reading GitHub

    @Test
    @Order(4)
    void getMeReturnsTheSignedInUser() {
        assertThat(call("github_get_me", Map.of())).contains(github.workspaceName());
    }

    @Test
    @Order(5)
    void readsAnIssueAndItsComments() {
        McpSchema.Tool list = tool("github_list_issues");
        McpSchema.Tool read = tool("github_issue_read");
        assertThat(list).as("github_list_issues").isNotNull();
        assertThat(read).as("github_issue_read").isNotNull();

        int number = firstNumber(call(list.name(), args(list, "perPage|per_page", 3)));
        String issue = call(read.name(), args(read, "method", "get", "issue_number|issueNumber", number));
        assertThat(issue).contains(String.valueOf(number));
        call(read.name(), args(read, "method", "get_comments", "issue_number|issueNumber", number));
    }

    @Test
    @Order(6)
    void searchesIssues() {
        McpSchema.Tool search = tool("github_search_issues");
        assumeTrue(search != null, "no github_search_issues tool");
        call(search.name(), args(search, "query|q", "repo:" + owner + "/" + repo + " is:issue", "perPage|per_page", 3));
    }

    @Test
    @Order(7)
    void readsAPullRequestItsFilesAndReviews() {
        McpSchema.Tool list = tool("github_list_pull_requests");
        McpSchema.Tool read = tool("github_pull_request_read");
        assertThat(list).as("github_list_pull_requests").isNotNull();
        assertThat(read).as("github_pull_request_read").isNotNull();

        int number = firstNumber(call(list.name(), args(list, "state", "all", "perPage|per_page", 3)));
        String pr = call(read.name(), args(read, "method", "get", "pullNumber|pull_number", number));
        assertThat(pr).contains(String.valueOf(number));
        call(read.name(), args(read, "method", "get_files", "pullNumber|pull_number", number));
        call(read.name(), args(read, "method", "get_reviews", "pullNumber|pull_number", number));
    }

    @Test
    @Order(8)
    void readsAFileAndCommits() {
        McpSchema.Tool file = tool("github_get_file_contents");
        assumeTrue(file != null, "no github_get_file_contents tool");
        call(file.name(), args(file, "path", "README.md"));

        McpSchema.Tool commits = tool("github_list_commits");
        assumeTrue(commits != null, "no github_list_commits tool");
        call(commits.name(), args(commits, "perPage|per_page", 3));
    }

    @Test
    @Order(9)
    void listsWorkflowRuns() {
        McpSchema.Tool actions = tool("github_actions_list");
        assumeTrue(actions != null, "no github_actions_list tool (actions toolset not enabled?)");
        call(actions.name(), args(actions, "method", "list_workflow_runs", "perPage|per_page", 3));
    }

    // ------------------------------------------------------------------ tokens

    @Test
    @Order(10)
    void expiredAccessTokenIsRefreshedAndStillWorks() throws Exception {
        Tokens current = github.tokens();
        assumeTrue(current.refreshToken() != null,
                "personal access token, or an OAuth App with non-expiring tokens: nothing to refresh");
        McpConnection expiring = new McpConnection(oauth, current.withExpiry(Instant.now()));
        github.close();
        github = expiring;

        github.listTools();
        LiveLogin.save(github);

        Tokens after = github.tokens();
        assertThat(after.accessToken()).isNotEqualTo(current.accessToken());
        assertThat(after.expiresAt()).isAfter(Instant.now().plusSeconds(600));
    }

    // ------------------------------------------------------------------ the agent, end to end

    @Test
    @Order(11)
    void agentAnswersAboutIssuesAndPullRequestsWithRealGroq() throws Exception {
        GroqChatModel groq = LiveLogin.chatModel(props);
        assumeTrue(groq != null, "GROQ_API_KEY not set in env or .env (or use LLM=local)");
        String model = props.getProperty("agent.model");

        McpConnection notion = LiveLogin.notion(LiveLogin.notionOAuth());
        try {
            CombinedTools tools = new CombinedTools(List.of(notion, github), c -> {});
            ChatAgent.Workspaces ws = new ChatAgent.Workspaces(notion.workspaceName(), Map.of("GitHub", github.workspaceName()));
            ChatAgent agent = agent(groq);

            List<ObjectNode> history = new ArrayList<>();
            String reply = agent.converse(tools, history, ws,
                    "What is the most recent open issue in the GitHub repository " + owner + "/" + repo
                            + "? Give its number, title, author and a one-line summary.");
            System.out.println("[live] issue reply:\n" + reply + "\n[live] tools used: " + toolsUsed(history));
            assertThat(toolsUsed(history)).as("the agent should have used a GitHub issue tool")
                    .anyMatch(n -> n.startsWith("github_") && n.contains("issue"));
            assertThat(reply).isNotBlank().doesNotStartWith("I stopped after");

            history = new ArrayList<>();
            reply = agent.converse(tools, history, ws,
                    "Look at the most recently updated pull request in " + owner + "/" + repo
                            + ": who opened it, what does it change (which files) and what is its review status?");
            System.out.println("[live] PR reply:\n" + reply + "\n[live] tools used: " + toolsUsed(history));
            assertThat(toolsUsed(history)).as("the agent should have used a GitHub pull request tool")
                    .anyMatch(n -> n.startsWith("github_") && n.contains("pull_request"));
            assertThat(reply).isNotBlank().doesNotStartWith("I stopped after");
        } finally {
            LiveLogin.save(notion);
            notion.close();
        }
    }
}
