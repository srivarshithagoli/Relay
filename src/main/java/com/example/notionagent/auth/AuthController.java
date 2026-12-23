package com.example.notionagent.auth;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.view.RedirectView;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * "Sign in with Notion" (required), "Connect Slack" and "Connect GitHub" (optional), each an
 * OAuth flow against that service's hosted MCP server. Tokens stay in the server-side session.
 */
@RestController
public class AuthController {

    private static final Logger log = LoggerFactory.getLogger(AuthController.class);
    private static final String STATE_KEY = "oauthState";
    private static final String VERIFIER_KEY = "oauthVerifier";
    private static final String SLACK_STATE_KEY = "slackOauthState";
    private static final String GITHUB_STATE_KEY = "githubOauthState";
    private static final String GITHUB_VERIFIER_KEY = "githubOauthVerifier";

    private final NotionOAuthService notion;
    private final SlackOAuthService slack;
    private final GitHubOAuthService github;

    public AuthController(NotionOAuthService notion, SlackOAuthService slack, GitHubOAuthService github) {
        this.notion = notion;
        this.slack = slack;
        this.github = github;
    }

    // ------------------------------------------------------------------ Notion

    @GetMapping("/oauth/login")
    public RedirectView login(HttpSession session) {
        String state = OAuthSupport.randomToken();
        String verifier = OAuthSupport.randomToken() + OAuthSupport.randomToken();
        session.setAttribute(STATE_KEY, state);
        session.setAttribute(VERIFIER_KEY, verifier);
        return new RedirectView(notion.authorizationUrl(state, verifier));
    }

    @GetMapping("/oauth/callback")
    public RedirectView callback(@RequestParam(required = false) String code,
                                 @RequestParam(required = false) String state,
                                 @RequestParam(required = false) String error,
                                 HttpServletRequest request) {
        HttpSession session = request.getSession();
        String expectedState = (String) session.getAttribute(STATE_KEY);
        String verifier = (String) session.getAttribute(VERIFIER_KEY);
        session.removeAttribute(STATE_KEY);
        session.removeAttribute(VERIFIER_KEY);

        if (error != null) return home("Notion sign-in was cancelled (" + error + ").");
        if (code == null || state == null || !state.equals(expectedState) || verifier == null) {
            return home("Sign-in failed: invalid or expired request. Please try again.");
        }
        try {
            Tokens tokens = notion.exchangeCode(code, verifier);
            request.changeSessionId(); // prevent session fixation
            UserSession old = UserSession.from(session);
            if (old != null) session.removeAttribute(UserSession.SESSION_KEY); // closes its connections
            session.setAttribute(UserSession.SESSION_KEY, new UserSession(new McpConnection(notion, tokens)));
            return new RedirectView("/");
        } catch (Exception e) {
            log.warn("Notion token exchange failed: {}", e.getMessage());
            return home("Sign-in failed while talking to Notion. Please try again.");
        }
    }

    @PostMapping("/oauth/logout")
    public ResponseEntity<Void> logout(HttpSession session) {
        UserSession user = UserSession.from(session);
        if (user != null) user.signOut();
        session.invalidate();
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ Slack (optional)

    @GetMapping("/oauth/slack/login")
    public RedirectView slackLogin(HttpSession session) {
        if (UserSession.from(session) == null) return home("Sign in with Notion first, then connect Slack.");
        if (!slack.isConfigured()) return home("Slack isn't set up on this server (SLACK_CLIENT_ID / SLACK_CLIENT_SECRET).");
        String state = OAuthSupport.randomToken();
        session.setAttribute(SLACK_STATE_KEY, state);
        return new RedirectView(slack.authorizationUrl(state));
    }

    @GetMapping("/oauth/slack/callback")
    public RedirectView slackCallback(@RequestParam(required = false) String code,
                                      @RequestParam(required = false) String state,
                                      @RequestParam(required = false) String error,
                                      HttpSession session) {
        String expectedState = (String) session.getAttribute(SLACK_STATE_KEY);
        session.removeAttribute(SLACK_STATE_KEY);
        UserSession user = UserSession.from(session);

        if (user == null) return home("Your session expired. Sign in with Notion, then connect Slack again.");
        if (error != null) return home("Slack connection was cancelled (" + error + ").");
        if (code == null || state == null || !state.equals(expectedState)) {
            return home("Connecting Slack failed: invalid or expired request. Please try again.");
        }
        try {
            Tokens tokens = slack.exchangeCode(code);
            user.connect(new McpConnection(slack, tokens));
            return new RedirectView("/");
        } catch (Exception e) {
            log.warn("Slack token exchange failed: {}", e.getMessage());
            return home("Connecting Slack failed: " + e.getMessage());
        }
    }

    @PostMapping("/oauth/slack/logout")
    public ResponseEntity<Void> slackLogout(HttpSession session) {
        UserSession user = UserSession.from(session);
        if (user != null) user.disconnect(slack.serviceName(), true);
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ GitHub (optional)

    @GetMapping("/oauth/github/login")
    public RedirectView githubLogin(HttpSession session) {
        if (UserSession.from(session) == null) return home("Sign in with Notion first, then connect GitHub.");
        if (!github.isConfigured()) return home("GitHub isn't set up on this server (GITHUB_CLIENT_ID / GITHUB_CLIENT_SECRET).");
        String state = OAuthSupport.randomToken();
        String verifier = OAuthSupport.randomToken() + OAuthSupport.randomToken();
        session.setAttribute(GITHUB_STATE_KEY, state);
        session.setAttribute(GITHUB_VERIFIER_KEY, verifier);
        return new RedirectView(github.authorizationUrl(state, verifier));
    }

    @GetMapping("/oauth/github/callback")
    public RedirectView githubCallback(@RequestParam(required = false) String code,
                                       @RequestParam(required = false) String state,
                                       @RequestParam(required = false) String error,
                                       HttpSession session) {
        String expectedState = (String) session.getAttribute(GITHUB_STATE_KEY);
        String verifier = (String) session.getAttribute(GITHUB_VERIFIER_KEY);
        session.removeAttribute(GITHUB_STATE_KEY);
        session.removeAttribute(GITHUB_VERIFIER_KEY);
        UserSession user = UserSession.from(session);

        if (user == null) return home("Your session expired. Sign in with Notion, then connect GitHub again.");
        if (error != null) return home("GitHub connection was cancelled (" + error + ").");
        if (code == null || state == null || !state.equals(expectedState) || verifier == null) {
            return home("Connecting GitHub failed: invalid or expired request. Please try again.");
        }
        try {
            Tokens tokens = github.exchangeCode(code, verifier);
            user.connect(new McpConnection(github, tokens));
            return new RedirectView("/");
        } catch (Exception e) {
            log.warn("GitHub token exchange failed: {}", e.getMessage());
            return home("Connecting GitHub failed: " + e.getMessage());
        }
    }

    public record TokenRequest(String token) {}

    /**
     * "Connect GitHub with a token": the user pastes a personal access token. Works without an
     * OAuth App. The token is kept only in the server-side session, like OAuth tokens.
     */
    @PostMapping("/oauth/github/token")
    public ResponseEntity<Map<String, String>> githubToken(@RequestBody(required = false) TokenRequest req,
                                                           HttpSession session) {
        UserSession user = UserSession.from(session);
        if (user == null) {
            return ResponseEntity.status(401).body(Map.of("error", "Sign in with Notion first, then connect GitHub."));
        }
        try {
            McpConnection conn = github.personalTokenConnection(req == null ? null : req.token());
            user.connect(conn);
            return ResponseEntity.ok(Map.of("githubUser", conn.workspaceName()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("error", e.getMessage()));
        } catch (Exception e) {
            log.warn("checking a GitHub token failed: {}", e.getClass().getSimpleName()); // never log the token
            return ResponseEntity.status(502).body(Map.of("error", "Could not reach GitHub to check the token. Please try again."));
        }
    }

    @PostMapping("/oauth/github/logout")
    public ResponseEntity<Void> githubLogout(HttpSession session) {
        UserSession user = UserSession.from(session);
        if (user != null) user.disconnect(github.serviceName(), true);
        return ResponseEntity.noContent().build();
    }

    // ------------------------------------------------------------------ status

    @GetMapping("/api/me")
    public ResponseEntity<Map<String, Object>> me(HttpSession session) {
        UserSession user = UserSession.from(session);
        Map<String, Object> me = new LinkedHashMap<>();
        me.put("signedIn", user != null);
        me.put("slackAvailable", slack.isConfigured());
        me.put("githubAvailable", github.isConfigured()); // OAuth ("Connect GitHub" button)
        me.put("githubTokenAvailable", true);              // personal access token, always possible
        if (user != null) {
            me.put("workspace", user.notion().workspaceName());
            McpConnection s = user.optional(slack.serviceName());
            me.put("slackConnected", s != null);
            if (s != null) me.put("slackWorkspace", s.workspaceName());
            McpConnection g = user.optional(github.serviceName());
            me.put("githubConnected", g != null);
            if (g != null) me.put("githubUser", g.workspaceName());
        }
        return ResponseEntity.ok(me);
    }

    private static RedirectView home(String message) {
        return new RedirectView("/?error=" + URLEncoder.encode(message, StandardCharsets.UTF_8));
    }
}
