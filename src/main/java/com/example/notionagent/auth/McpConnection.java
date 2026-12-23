package com.example.notionagent.auth;

import com.example.notionagent.agent.McpTools;
import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * One user's connection to one hosted MCP server (Notion, Slack or GitHub): their OAuth tokens, kept
 * fresh, and an MCP client that sends the current access token on every request.
 */
public class McpConnection implements McpTools {

    private static final Logger log = LoggerFactory.getLogger(McpConnection.class);
    private static final Duration REFRESH_MARGIN = Duration.ofMinutes(2);

    private final TokenSource source;
    private volatile Tokens tokens;
    private McpSyncClient mcp;
    private List<McpSchema.Tool> toolCache;

    public McpConnection(TokenSource source, Tokens tokens) {
        this.source = source;
        this.tokens = tokens;
    }

    public String serviceName() {
        return source.serviceName();
    }

    public String workspaceName() {
        return tokens.workspaceName();
    }

    /** The current tokens (for tests and diagnostics; never send them to the browser). */
    public Tokens tokens() {
        return tokens;
    }

    /** Refreshes the access token if it's about to expire. Refresh tokens rotate, so this is serialized. */
    public synchronized void ensureFreshToken() {
        if (!Instant.MAX.equals(tokens.expiresAt()) && Instant.now().plus(REFRESH_MARGIN).isAfter(tokens.expiresAt())) {
            tokens = source.refresh(tokens);
            log.debug("refreshed {} token for {}", source.serviceName(), tokens.workspaceName());
        }
    }

    /** The MCP client, connected on first use. */
    private synchronized McpSyncClient mcp() {
        ensureFreshToken();
        if (mcp == null) {
            URI uri = URI.create(source.mcpUrl());
            String base = uri.getScheme() + "://" + uri.getAuthority();
            HttpClientStreamableHttpTransport transport = HttpClientStreamableHttpTransport
                    .builder(base)
                    .endpoint(uri.getRawPath())
                    .addHttpRequestCustomizer((builder, method, u, body, ctx) -> {
                        builder.header("Authorization", "Bearer " + tokens.accessToken());
                        source.mcpHeaders().forEach(builder::header);
                    })
                    .build();
            mcp = McpClient.sync(transport)
                    .clientInfo(new McpSchema.Implementation("notion-agent", "0.1.0"))
                    .requestTimeout(Duration.ofSeconds(90))
                    .build();
            mcp.initialize();
        }
        return mcp;
    }

    /**
     * All of the server's tools (every page of the list), fetched once. Names carry the service's
     * {@link TokenSource#toolPrefix() tool prefix}, if any.
     */
    @Override
    public synchronized List<McpSchema.Tool> listTools() {
        if (toolCache == null) {
            String prefix = source.toolPrefix();
            List<McpSchema.Tool> all = new ArrayList<>();
            String cursor = null;
            do {
                McpSchema.ListToolsResult page = cursor == null ? mcp().listTools() : mcp().listTools(cursor);
                for (McpSchema.Tool t : page.tools()) {
                    if (source.readOnly() && !isReadOnly(t)) {
                        log.info("hiding {} tool {}: not marked read-only", source.serviceName(), t.name());
                        continue;
                    }
                    all.add(prefix.isEmpty() ? t : renamed(t, prefix + t.name()));
                }
                cursor = page.nextCursor();
            } while (cursor != null && !cursor.isEmpty());
            toolCache = List.copyOf(all);
        }
        return toolCache;
    }

    /** False only when the server says the tool may change things (readOnlyHint=false). */
    static boolean isReadOnly(McpSchema.Tool t) {
        return t.annotations() == null || !Boolean.FALSE.equals(t.annotations().readOnlyHint());
    }

    private static McpSchema.Tool renamed(McpSchema.Tool t, String name) {
        return new McpSchema.Tool(name, t.title(), t.description(), t.inputSchema(), t.outputSchema(),
                t.annotations(), t.meta(), t.icons());
    }

    /** Calls a tool by the name {@link #listTools()} gave it. */
    @Override
    public McpSchema.CallToolResult callTool(String name, Map<String, Object> arguments) {
        String prefix = source.toolPrefix();
        String serverName = !prefix.isEmpty() && name.startsWith(prefix) ? name.substring(prefix.length()) : name;
        if (source.readOnly() && listTools().stream().noneMatch(t -> t.name().equals(name))) {
            throw new IllegalArgumentException("Tool not available (" + source.serviceName() + " is read-only): " + name);
        }
        return mcp().callTool(new McpSchema.CallToolRequest(serverName, arguments));
    }

    public synchronized void close() {
        if (mcp != null) {
            try {
                mcp.closeGracefully();
            } catch (Exception e) {
                log.debug("closing {} MCP client: {}", source.serviceName(), e.getMessage());
            }
            mcp = null;
        }
    }

    /** Closes the client and revokes the tokens. */
    public void signOut() {
        close();
        source.revoke(tokens);
    }
}
