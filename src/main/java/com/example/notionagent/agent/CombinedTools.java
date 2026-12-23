package com.example.notionagent.agent;

import com.example.notionagent.auth.McpConnection;
import com.example.notionagent.auth.ReauthorizationRequired;
import io.modelcontextprotocol.spec.McpSchema;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The tools of several MCP connections as one set, routing each call to the connection that
 * offers the tool. The first connection (Notion) is required: its failures propagate. Any other
 * (Slack) is optional: if its sign-in has expired it is dropped and the chat goes on without it.
 */
public class CombinedTools implements McpTools {

    private static final Logger log = LoggerFactory.getLogger(CombinedTools.class);

    private final List<McpConnection> connections;
    private final Consumer<McpConnection> onOptionalExpired;
    private Map<String, McpConnection> owners;

    public CombinedTools(List<McpConnection> connections, Consumer<McpConnection> onOptionalExpired) {
        this.connections = connections;
        this.onOptionalExpired = onOptionalExpired;
    }

    @Override
    public synchronized List<McpSchema.Tool> listTools() {
        List<McpSchema.Tool> all = new ArrayList<>();
        owners = new LinkedHashMap<>();
        for (int i = 0; i < connections.size(); i++) {
            McpConnection c = connections.get(i);
            List<McpSchema.Tool> tools;
            try {
                tools = c.listTools();
            } catch (ReauthorizationRequired e) {
                if (i == 0) throw e;
                log.info("{} sign-in expired; continuing without it", c.serviceName());
                onOptionalExpired.accept(c);
                continue;
            }
            for (McpSchema.Tool t : tools) {
                if (owners.putIfAbsent(t.name(), c) == null) all.add(t);
                else log.warn("tool {} offered by more than one service; using {}", t.name(), owners.get(t.name()).serviceName());
            }
        }
        return all;
    }

    @Override
    public McpSchema.CallToolResult callTool(String name, Map<String, Object> arguments) {
        McpConnection c;
        synchronized (this) {
            if (owners == null) listTools();
            c = owners.get(name);
        }
        if (c == null) throw new IllegalArgumentException("Unknown tool: " + name);
        try {
            return c.callTool(name, arguments);
        } catch (ReauthorizationRequired e) {
            if (c != connections.getFirst()) onOptionalExpired.accept(c);
            throw e;
        }
    }

    /** Names of the connected services and their workspaces, e.g. for the system prompt. */
    public List<McpConnection> connections() {
        return connections;
    }
}
