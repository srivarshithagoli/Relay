package com.example.notionagent.agent;

import com.example.notionagent.auth.ReauthorizationRequired;
import com.example.notionagent.auth.UserSession;
import com.example.notionagent.llm.ChatModel;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * The agent: an LLM (Groq in production) using the tools of Notion's hosted MCP server and,
 * when connected, Slack's, driven by a manual tool-calling loop. The MCP calls are made from
 * this server with the signed-in user's own tokens.
 */
@Service
public class ChatAgent {

    private static final Logger log = LoggerFactory.getLogger(ChatAgent.class);

    /**
     * The workspaces the user has connected: their Notion workspace, plus optional services by
     * name ("Slack", "GitHub") with their workspace / account names.
     */
    public record Workspaces(String notion, Map<String, String> optional) {
        public static Workspaces of(UserSession s) {
            Map<String, String> opt = new LinkedHashMap<>();
            for (var c : s.optionalConnections()) opt.put(c.serviceName(), c.workspaceName());
            return new Workspaces(s.notion().workspaceName(), opt);
        }

        public static Workspaces notionOnly(String notion) {
            return new Workspaces(notion, Map.of());
        }
    }

    private final ChatModel llm;
    private final ObjectMapper json = new ObjectMapper();
    private final int maxToolRounds;
    private final int maxToolResultChars;
    private final Set<String> allowedTools;
    private final int maxToolDescriptionChars;
    private final int maxSchemaDescriptionChars;
    private final int maxRequestChars;

    @Autowired
    public ChatAgent(ChatModel llm,
                       @Value("${agent.max-tool-rounds}") int maxToolRounds,
                       @Value("${agent.max-tool-result-chars}") int maxToolResultChars,
                       @Value("${agent.allowed-tools}") List<String> allowedTools,
                       @Value("${agent.max-tool-description-chars:0}") int maxToolDescriptionChars,
                       @Value("${agent.max-schema-description-chars:0}") int maxSchemaDescriptionChars,
                       @Value("${agent.max-request-chars:0}") int maxRequestChars) {
        this.llm = llm;
        this.maxToolRounds = maxToolRounds;
        this.maxToolResultChars = maxToolResultChars;
        this.allowedTools = allowedTools.stream().map(String::strip).collect(Collectors.toSet());
        this.maxToolDescriptionChars = maxToolDescriptionChars;
        this.maxSchemaDescriptionChars = maxSchemaDescriptionChars;
        this.maxRequestChars = maxRequestChars;
    }

    /** Without tool-definition compaction. */
    public ChatAgent(ChatModel llm, int maxToolRounds, int maxToolResultChars, List<String> allowedTools) {
        this(llm, maxToolRounds, maxToolResultChars, allowedTools, 0, 0, 0);
    }

    private static String systemPrompt(Workspaces ws) {
        StringBuilder p = new StringBuilder("""
                You are a personal knowledge assistant. The user's Notion workspace ("%s") is your \
                knowledge base: notes, projects, tasks, journals, databases and documents. You reach it \
                through Notion's tools (names starting with notion-).
                """.formatted(ws.notion()));
        String slack = ws.optional().get("Slack");
        if (slack != null) {
            p.append("""
                    You can also read the user's Slack workspace ("%s") through Slack's tools (names \
                    starting with slack_): messages, channels, threads, people and files. Use Slack for \
                    conversations, discussions, decisions and who said what; use Notion for documents and notes.
                    """.formatted(slack));
        }
        String github = ws.optional().get("GitHub");
        if (github != null) {
            p.append("""
                    You can also read GitHub as the user "%s" through GitHub's tools (names starting with \
                    github_): repositories, code, files, commits, issues, pull requests, workflow runs, \
                    notifications and discussions. Use GitHub for questions about code, repositories, bugs, \
                    issues and pull requests. "My" repositories, issues or pull requests are those of "%s"; \
                    when the user names a repository (owner/name), use exactly that owner and name. Read one \
                    issue with github_issue_read (method "get", then "get_comments") and one pull request with \
                    github_pull_request_read (method "get", "get_files", "get_diff", "get_reviews", \
                    "get_review_comments", "get_status"). Find and list them with github_search_issues and \
                    github_search_pull_requests.
                    """.formatted(github, github));
        }
        if (!ws.optional().isEmpty()) {
            p.append("When a question could be answered by more than one service, check each of them.\n");
        }
        p.append("""

                How to work:
                - Answer from their workspace, not from general knowledge, whenever the question is about \
                them, their work, plans, notes or anything they might have written down. Search first, \
                then read the most relevant results in full. Try other keywords if the first search finds \
                nothing relevant.
                - If you need to know who the user is, use notion-get-self.
                - Cite your sources: Notion pages by title with their URL, Slack messages by channel, \
                author and date, GitHub items by repository and number or path (with links when the \
                tools give them).
                - If the workspace does not contain the answer, say so plainly rather than guessing, and \
                say what you searched for. You may add general knowledge only when clearly labelled as such.
                - You have read-only access: you cannot create or edit pages, send or change Slack \
                messages, or change anything on GitHub.
                - Keep answers concise and well organised; use short lists for multiple items.
                """);
        return p.toString();
    }

    /** Chat for a signed-in user; their history is kept in their session. */
    public String chat(UserSession session, String userMessage) {
        synchronized (session) {
            return converse(session.tools(), session.history, Workspaces.of(session), userMessage);
        }
    }

    /**
     * Runs one user turn: appends to {@code history}, calls the model and the tools until the
     * model gives a final answer, and returns that answer.
     */
    public String converse(McpTools mcp, List<ObjectNode> history, Workspaces workspaces, String userMessage) {
        ArrayNode tools = toolsFor(mcp);
        String system = systemPrompt(workspaces);
        history.add(message("user", "(Today is " + LocalDate.now() + ")\n\n" + userMessage));

        for (int round = 0; round < maxToolRounds; round++) {
            fitRequest(system, history, tools);
            JsonNode choice = llm.complete(system, history, tools).path("choices").path(0);
            JsonNode msg = choice.path("message");
            String finish = choice.path("finish_reason").asText();
            JsonNode toolCalls = msg.path("tool_calls");

            // Keep only the fields the API accepts back as an assistant message.
            ObjectNode assistant = json.createObjectNode().put("role", "assistant");
            if (msg.hasNonNull("content")) assistant.put("content", msg.get("content").asText());
            if (toolCalls.isArray() && !toolCalls.isEmpty()) assistant.set("tool_calls", toolCalls);
            history.add(assistant);

            if (toolCalls.isArray() && !toolCalls.isEmpty()) {
                for (JsonNode call : toolCalls) history.add(runTool(mcp, call));
                continue;
            }
            String text = msg.path("content").asText("").strip();
            if ("length".equals(finish)) text += "\n\n_(answer cut off: max tokens reached)_";
            return text;
        }
        return "I stopped after " + maxToolRounds + " tool rounds without a final answer. "
                + "Try a more specific question.";
    }

    static final String REMOVED_TOOL_RESULT = "[earlier tool result removed to stay within the model's size limit]";
    /** The newest tool results are cut to no less than this, even if the request stays over the limit. */
    static final int MIN_NEWEST_TOOL_RESULT_CHARS = 1500;

    /**
     * Keeps one request under agent.max-request-chars (0: no limit): first replaces the oldest tool
     * results with a placeholder, then drops the oldest whole turns, then removes earlier results
     * of the current turn, and finally shortens the newest results (never removes them). The
     * latest user message stays.
     */
    void fitRequest(String system, List<ObjectNode> history, ArrayNode tools) {
        if (maxRequestChars <= 0) return;
        int fixed = system.length() + (tools == null ? 0 : tools.toString().length());
        int size = fixed + history.stream().mapToInt(m -> m.toString().length()).sum();
        // The tool results of the current turn (after the last user message) are kept if possible.
        int lastUser = lastUserIndex(history);
        for (int i = 0; i < history.size() && size > maxRequestChars; i++) {
            ObjectNode m = history.get(i);
            if (i < lastUser && "tool".equals(m.path("role").asText())
                    && !REMOVED_TOOL_RESULT.equals(m.path("content").asText())) {
                int before = m.toString().length();
                m.put("content", REMOVED_TOOL_RESULT);
                size -= before - m.toString().length();
            }
        }
        // Then drop whole old turns, so no tool message is left without its assistant tool call.
        while (size > maxRequestChars && lastUserIndex(history) > 0) {
            do {
                size -= history.removeFirst().toString().length();
            } while (!history.isEmpty() && !"user".equals(history.getFirst().path("role").asText()));
        }
        // Then earlier tool results of the current turn, but never the newest round: the model
        // asked for those and must see them, or it just calls the same tool again.
        int lastAssistant = lastIndexOfRole(history, "assistant");
        for (int i = 0; i < lastAssistant && size > maxRequestChars; i++) {
            ObjectNode m = history.get(i);
            if ("tool".equals(m.path("role").asText()) && !REMOVED_TOOL_RESULT.equals(m.path("content").asText())) {
                int before = m.toString().length();
                m.put("content", REMOVED_TOOL_RESULT);
                size -= before - m.toString().length();
            }
        }
        // Finally, shorten (not remove) the newest results, keeping the start of each.
        for (int i = Math.max(lastAssistant + 1, 0); i < history.size() && size > maxRequestChars; i++) {
            ObjectNode m = history.get(i);
            if (!"tool".equals(m.path("role").asText())) continue;
            String content = m.path("content").asText();
            int keep = Math.max(MIN_NEWEST_TOOL_RESULT_CHARS, content.length() - (size - maxRequestChars));
            if (keep < content.length()) {
                int before = m.toString().length();
                m.put("content", shrink(content, keep));
                size -= before - m.toString().length();
            }
        }
        if (size > maxRequestChars) log.warn("request is {} chars, over agent.max-request-chars={}", size, maxRequestChars);
    }

    private static int lastIndexOfRole(List<ObjectNode> history, String role) {
        for (int i = history.size() - 1; i >= 0; i--) {
            if (role.equals(history.get(i).path("role").asText())) return i;
        }
        return -1;
    }

    private static int lastUserIndex(List<ObjectNode> history) {
        for (int i = history.size() - 1; i >= 0; i--) {
            if ("user".equals(history.get(i).path("role").asText())) return i;
        }
        return -1;
    }

    public void reset(UserSession session) {
        synchronized (session) {
            session.history.clear();
        }
    }

    private ObjectNode message(String role, String content) {
        return json.createObjectNode().put("role", role).put("content", content);
    }

    // ------------------------------------------------------------------ MCP tools

    /** Allowlist entries are exact tool names, or prefixes ending in * (a lone * allows every tool). */
    private boolean allowed(String toolName) {
        if (allowedTools.contains(toolName)) return true;
        for (String a : allowedTools) {
            if (a.endsWith("*") && toolName.startsWith(a.substring(0, a.length() - 1))) return true;
        }
        return false;
    }

    /** The Notion MCP tools this agent may use, in Groq's function-tool format. */
    public ArrayNode toolsFor(McpTools mcp) {
        ArrayNode arr = json.createArrayNode();
        for (McpSchema.Tool t : mcp.listTools()) {
            if (!allowed(t.name())) continue;
            Map<String, Object> schema = t.inputSchema() == null
                    ? new HashMap<>(Map.of("type", "object", "properties", Map.of()))
                    : new LinkedHashMap<>(t.inputSchema());
            schema.remove("$schema");
            hideWorkspaceParam(schema);
            ObjectNode fn = json.createObjectNode()
                    .put("name", t.name())
                    .put("description", shorten(t.description() == null ? "" : t.description(), maxToolDescriptionChars));
            JsonNode params = json.valueToTree(schema);
            if (maxSchemaDescriptionChars > 0) compactSchema(params, -1);
            fn.set("parameters", params);
            ObjectNode tool = json.createObjectNode().put("type", "function");
            tool.set("function", fn);
            arr.add(tool);
        }
        return arr;
    }

    /**
     * Each sign-in is one workspace, so Notion's optional "workspace" parameter (only needed when a
     * connection covers several) is hidden: models tend to fill it with null, which fails validation.
     */
    @SuppressWarnings("unchecked")
    private static void hideWorkspaceParam(Map<String, Object> schema) {
        Object required = schema.get("required");
        if (required instanceof List<?> r && r.contains("workspace")) return;
        if (schema.get("properties") instanceof Map<?, ?> props && props.containsKey("workspace")) {
            Map<String, Object> copy = new LinkedHashMap<>((Map<String, Object>) props);
            copy.remove("workspace");
            schema.put("properties", copy);
        }
    }

    /** Validation-only keywords: Notion enforces them, the model doesn't need to read them. */
    private static final List<String> VALIDATION_KEYWORDS = List.of(
            "examples", "$comment", "markdownDescription", "default", "additionalProperties",
            "minLength", "maxLength", "minItems", "maxItems", "minimum", "maximum", "pattern", "format");

    /**
     * Shrinks a JSON schema to save model tokens: descriptions are shortened and kept only on the
     * tool's top-level parameters, and validation-only keywords are dropped. The structure (types,
     * properties, enums, required, $ref/$defs) is kept so the model can still build valid calls.
     */
    private void compactSchema(JsonNode node, int depth) {
        if (node instanceof ObjectNode obj) {
            obj.remove(VALIDATION_KEYWORDS);
            JsonNode d = obj.get("description");
            if (d != null && d.isTextual()) {
                if (depth <= 1) obj.put("description", shorten(d.asText(), maxSchemaDescriptionChars));
                else obj.remove("description");
            }
            obj.properties().forEach(e -> {
                if (e.getValue().isContainerNode()) compactSchema(e.getValue(), depth + 1);
            });
        } else if (node.isArray()) {
            node.forEach(n -> compactSchema(n, depth));
        }
    }

    /** Cuts text to at most max chars, at a sentence or word boundary when possible (max <= 0: no limit). */
    static String shorten(String text, int max) {
        String s = text.strip();
        if (max <= 0 || s.length() <= max) return s;
        String cut = s.substring(0, max);
        int sentence = Math.max(cut.lastIndexOf(". "), cut.lastIndexOf(".\n"));
        if (sentence >= max / 2) return cut.substring(0, sentence + 1);
        int space = cut.lastIndexOf(' ');
        return (space >= max / 2 ? cut.substring(0, space) : cut) + "…";
    }

    private ObjectNode runTool(McpTools mcp, JsonNode call) {
        String id = call.path("id").asText();
        String name = call.path("function").path("name").asText();
        String output;
        try {
            if (!allowed(name)) throw new IllegalArgumentException("Tool not available: " + name);
            Map<String, Object> args = json.readValue(
                    call.path("function").path("arguments").asText("{}"), new TypeReference<>() {});
            log.info("mcp tool {} {}", name, args.keySet()); // values may hold private search terms
            McpSchema.CallToolResult result = mcp.callTool(name, args);
            output = resultText(result);
            if (Boolean.TRUE.equals(result.isError())) {
                log.warn("mcp tool {} returned an error: {}", name, shorten(output.replaceAll("\\s+", " "), 300));
            } else {
                log.debug("mcp tool {} -> {} chars", name, output.length());
            }
        } catch (ReauthorizationRequired e) {
            if ("Notion".equals(e.serviceName())) throw e; // can't go on without Notion: sign in again
            output = "Error: " + e.getMessage() + " (" + e.serviceName() + " is disconnected for the rest of this chat.)";
        } catch (Exception e) {
            log.warn("mcp tool {} failed: {}", name, e.getMessage());
            output = "Error: " + e.getMessage();
        }
        return json.createObjectNode()
                .put("role", "tool")
                .put("tool_call_id", id)
                .put("content", output);
    }

    private String resultText(McpSchema.CallToolResult result) {
        StringBuilder sb = new StringBuilder();
        if (Boolean.TRUE.equals(result.isError())) sb.append("Error: ");
        List<String> parts = new java.util.ArrayList<>();
        for (McpSchema.Content c : result.content()) {
            if (c instanceof McpSchema.TextContent text) {
                parts.add(text.text());
            } else if (c instanceof McpSchema.EmbeddedResource er
                    && er.resource() instanceof McpSchema.TextResourceContents trc) {
                // e.g. GitHub's get_file_contents returns the file as an embedded text resource
                parts.add("[" + trc.uri() + "]\n" + trc.text());
            } else {
                parts.add("[" + c.type() + " content omitted]");
            }
        }
        if (result.content().isEmpty() && result.structuredContent() != null) {
            parts.add(json.valueToTree(result.structuredContent()).toString());
        }
        int budget = Math.max(0, maxToolResultChars - sb.length());
        int total = parts.stream().mapToInt(p -> p.length() + 1).sum();
        for (String part : parts) {
            // Share the budget between parts in proportion to their size.
            int share = total <= budget ? part.length() : (int) ((long) budget * (part.length() + 1) / total);
            sb.append(shrink(part, share)).append('\n');
        }
        return sb.toString();
    }

    static final String TRUNCATED = "\n...[truncated]";
    private static final int[] JSON_STRING_LIMITS = {1000, 400, 160, 60};

    /**
     * Cuts text to about max chars. JSON is shrunk by shortening its long string values (issue
     * bodies, descriptions, diffs) and dropping nulls, so ids, numbers, titles and URLs survive;
     * other text, or JSON that is still too big, is cut at the end.
     */
    String shrink(String text, int max) {
        if (text.length() <= max) return text;
        String t = text.strip();
        if (t.startsWith("{") || t.startsWith("[")) {
            try {
                JsonNode tree = json.readTree(t);
                for (int limit : JSON_STRING_LIMITS) {
                    String compact = shortenStrings(tree.deepCopy(), limit).toString();
                    if (compact.length() <= max) return compact;
                }
                t = shortenStrings(tree, JSON_STRING_LIMITS[JSON_STRING_LIMITS.length - 1]).toString();
            } catch (Exception notJson) {
                // plain text
            }
        }
        if (t.length() <= max) return t;
        return t.substring(0, Math.max(0, max - TRUNCATED.length())) + TRUNCATED;
    }

    private static JsonNode shortenStrings(JsonNode node, int limit) {
        if (node instanceof ObjectNode obj) {
            List<String> nulls = new java.util.ArrayList<>();
            obj.properties().forEach(e -> {
                JsonNode v = e.getValue();
                if (v.isNull()) nulls.add(e.getKey());
                else if (v.isTextual() && v.asText().length() > limit) obj.put(e.getKey(), v.asText().substring(0, limit) + "…");
                else if (v.isContainerNode()) shortenStrings(v, limit);
            });
            obj.remove(nulls);
        } else if (node instanceof ArrayNode arr) {
            for (int i = 0; i < arr.size(); i++) {
                JsonNode v = arr.get(i);
                if (v.isTextual() && v.asText().length() > limit) arr.set(i, arr.textNode(v.asText().substring(0, limit) + "…"));
                else if (v.isContainerNode()) shortenStrings(v, limit);
            }
        }
        return node;
    }
}
