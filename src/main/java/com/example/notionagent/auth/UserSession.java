package com.example.notionagent.auth;

import com.example.notionagent.agent.CombinedTools;
import com.example.notionagent.agent.McpTools;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.HttpSession;
import jakarta.servlet.http.HttpSessionBindingEvent;
import jakarta.servlet.http.HttpSessionBindingListener;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * One signed-in user, kept in the server-side HTTP session (only the session cookie reaches the
 * browser): their Notion connection (required), their optional connections (Slack, GitHub) and
 * their chat history. Closed when the session ends.
 */
public class UserSession implements HttpSessionBindingListener {

    public static final String SESSION_KEY = "userSession";

    private final McpConnection notion;
    /** Optional connections by service name ("Slack", "GitHub"). Guard with synchronized(optional). */
    private final Map<String, McpConnection> optional = new LinkedHashMap<>();

    /** Chat history without the system message. Guard with synchronized(this). */
    public final List<ObjectNode> history = new ArrayList<>();

    public UserSession(McpConnection notion) {
        this.notion = notion;
    }

    public static UserSession from(HttpSession session) {
        return session == null ? null : (UserSession) session.getAttribute(SESSION_KEY);
    }

    public McpConnection notion() {
        return notion;
    }

    /** An optional connection, or null if that service isn't connected. */
    public McpConnection optional(String service) {
        synchronized (optional) {
            return optional.get(service);
        }
    }

    /** The connected optional services, in the order they were connected. */
    public List<McpConnection> optionalConnections() {
        synchronized (optional) {
            return List.copyOf(optional.values());
        }
    }

    /** Connects (or reconnects) an optional service, closing its previous connection. */
    public void connect(McpConnection connection) {
        McpConnection old;
        synchronized (optional) {
            old = optional.put(connection.serviceName(), connection);
        }
        if (old != null) old.close();
    }

    /** Disconnects an optional service; with signOut, also revokes its token. */
    public void disconnect(String service, boolean signOut) {
        McpConnection old;
        synchronized (optional) {
            old = optional.remove(service);
        }
        if (old != null) {
            if (signOut) old.signOut();
            else old.close();
        }
    }

    /** The tools of every connected service, as one set for the agent. */
    public McpTools tools() {
        List<McpConnection> all = new ArrayList<>();
        all.add(notion);
        all.addAll(optionalConnections());
        return new CombinedTools(all, this::dropExpired);
    }

    /** An optional service's sign-in expired mid-chat: keep chatting without it. */
    private void dropExpired(McpConnection conn) {
        synchronized (optional) {
            if (optional.get(conn.serviceName()) != conn) return;
        }
        disconnect(conn.serviceName(), false);
    }

    public void signOut() {
        for (McpConnection c : optionalConnections()) disconnect(c.serviceName(), true);
        notion.signOut();
    }

    @Override
    public void valueUnbound(HttpSessionBindingEvent event) {
        // session expired or user signed out
        optionalConnections().forEach(McpConnection::close);
        notion.close();
    }
}
