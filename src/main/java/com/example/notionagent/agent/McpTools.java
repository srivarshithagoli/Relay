package com.example.notionagent.agent;

import io.modelcontextprotocol.spec.McpSchema;

import java.util.List;
import java.util.Map;

/** MCP tools available to one user (from Notion, Slack, or both). */
public interface McpTools {

    List<McpSchema.Tool> listTools();

    McpSchema.CallToolResult callTool(String name, Map<String, Object> arguments);
}
