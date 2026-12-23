package com.example.notionagent.web;

import com.example.notionagent.agent.ChatAgent;
import com.example.notionagent.auth.ReauthorizationRequired;
import com.example.notionagent.auth.UserSession;
import jakarta.servlet.http.HttpSession;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientResponseException;

import java.util.Map;

/** Chat for the signed-in user. Their connections live in the server-side session. */
@RestController
@RequestMapping("/api")
public class ChatController {

    private static final Logger log = LoggerFactory.getLogger(ChatController.class);

    public record ChatRequest(@NotBlank String message) {}
    public record ChatResponse(String reply) {}

    /** No Notion connection in this session. */
    static class NotSignedIn extends RuntimeException {}

    private final ChatAgent agent;

    public ChatController(ChatAgent agent) {
        this.agent = agent;
    }

    @PostMapping("/chat")
    public ChatResponse chat(HttpSession session, @Valid @RequestBody ChatRequest req) {
        return new ChatResponse(agent.chat(connection(session), req.message()));
    }

    @DeleteMapping("/chat")
    public ResponseEntity<Void> reset(HttpSession session) {
        agent.reset(connection(session));
        return ResponseEntity.noContent().build();
    }

    private static UserSession connection(HttpSession session) {
        UserSession user = UserSession.from(session);
        if (user == null) throw new NotSignedIn();
        return user;
    }

    @ExceptionHandler(NotSignedIn.class)
    public ResponseEntity<Map<String, String>> notSignedIn() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", "Please sign in with Notion."));
    }

    /** Notion's sign-in expired (Slack's is handled in the chat): sign the user out. */
    @ExceptionHandler(ReauthorizationRequired.class)
    public ResponseEntity<Map<String, String>> reauth(ReauthorizationRequired e, HttpSession session) {
        session.removeAttribute(UserSession.SESSION_KEY);
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(Map.of("error", e.getMessage()));
    }

    /** The model server (Groq, or a local llama-server / Ollama) could not be reached. */
    @ExceptionHandler(ResourceAccessException.class)
    public ResponseEntity<Map<String, String>> unreachable(ResourceAccessException e) {
        log.warn("model server unreachable: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(Map.of("error",
                "Could not reach the language model. If you use a local model, is llama-server (or Ollama) running?"));
    }

    @ExceptionHandler(RestClientResponseException.class)
    public ResponseEntity<Map<String, String>> upstream(RestClientResponseException e) {
        log.warn("upstream error {}: {}", e.getStatusCode(), e.getResponseBodyAsString());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                .body(Map.of("error", "Upstream API error (" + e.getStatusCode() + "): " + e.getResponseBodyAsString()));
    }
}
