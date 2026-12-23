package com.example.notionagent.auth;

import java.util.Map;

/** A service's OAuth token endpoint, as an MCP connection needs it. */
public interface TokenSource {

    /** "Notion" or "Slack", for messages. */
    String serviceName();

    /** The service's MCP endpoint, e.g. https://mcp.notion.com/mcp. */
    String mcpUrl();

    /**
     * Exchanges the refresh token for new tokens (refresh tokens may rotate).
     *
     * @throws ReauthorizationRequired if the user must sign in again
     */
    Tokens refresh(Tokens current);

    /** Best-effort revocation on sign-out; never throws. */
    void revoke(Tokens tokens);

    /** Extra HTTP headers for every MCP request (e.g. GitHub's read-only switch). */
    default Map<String, String> mcpHeaders() {
        return Map.of();
    }

    /**
     * Prefix added to this server's tool names as the model sees them, for servers whose tool
     * names don't say which service they belong to (GitHub's get_file_contents, ...). Empty: none.
     */
    default String toolPrefix() {
        return "";
    }

    /**
     * True if only tools the server marks as read-only may be used: tools annotated with
     * readOnlyHint=false are hidden and refused (a second line of defence behind the server's
     * own read-only mode).
     */
    default boolean readOnly() {
        return false;
    }
}
