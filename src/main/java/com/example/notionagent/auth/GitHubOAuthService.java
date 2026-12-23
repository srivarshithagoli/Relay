package com.example.notionagent.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * "Connect GitHub": OAuth (with PKCE) for GitHub's remote MCP server, acting with the signed-in
 * user's own GitHub token. GitHub has no dynamic client registration, so this uses a GitHub
 * OAuth App's client ID and secret (GITHUB_CLIENT_ID / GITHUB_CLIENT_SECRET).
 *
 * <p>Read-only is enforced by GitHub's MCP server: the /readonly endpoint and the
 * X-MCP-Readonly header expose only read tools, whatever the token's scopes allow.
 * GitHub answers token errors with HTTP 200 and an {@code "error"} field.
 */
@Service
public class GitHubOAuthService implements TokenSource {

    private static final Logger log = LoggerFactory.getLogger(GitHubOAuthService.class);
    private static final String AUTHORIZE_URL = "https://github.com/login/oauth/authorize";
    private static final String TOKEN_URL = "https://github.com/login/oauth/access_token";
    private static final String API_URL = "https://api.github.com";
    /** GitHub errors after which only a new sign-in helps. */
    private static final Set<String> REAUTH_ERRORS = Set.of("bad_refresh_token", "bad_verification_code");

    private final RestClient http = RestClient.create();
    private final ObjectMapper json = new ObjectMapper();
    private final String clientId;
    private final String clientSecret;
    private final String redirectUri;
    private final String scopes;
    private final String mcpUrl;
    private final String toolsets;

    /**
     * @param toolsets GitHub MCP toolsets to enable (X-MCP-Toolsets), e.g. repos, issues,
     *                 pull_requests; empty for GitHub's default set
     */
    public GitHubOAuthService(@Value("${app.base-url}") String baseUrl,
                              @Value("${github.client-id:}") String clientId,
                              @Value("${github.client-secret:}") String clientSecret,
                              @Value("${github.scopes}") List<String> scopes,
                              @Value("${github.mcp-url:https://api.githubcopilot.com/mcp/readonly}") String mcpUrl,
                              @Value("${github.toolsets:}") List<String> toolsets) {
        this.clientId = clientId == null ? "" : clientId.strip();
        this.clientSecret = clientSecret == null ? "" : clientSecret.strip();
        this.redirectUri = baseUrl.replaceAll("/+$", "") + "/oauth/github/callback";
        this.scopes = String.join(" ", scopes.stream().map(String::strip).filter(s -> !s.isEmpty()).toList());
        this.mcpUrl = mcpUrl;
        this.toolsets = toolsets == null ? "" : String.join(",",
                toolsets.stream().map(String::strip).filter(s -> !s.isEmpty()).toList());
    }

    /** True when GITHUB_CLIENT_ID and GITHUB_CLIENT_SECRET are set. */
    public boolean isConfigured() {
        return !clientId.isEmpty() && !clientSecret.isEmpty();
    }

    @Override
    public String serviceName() {
        return "GitHub";
    }

    @Override
    public String mcpUrl() {
        return mcpUrl;
    }

    @Override
    public Map<String, String> mcpHeaders() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("X-MCP-Readonly", "true");
        if (!toolsets.isEmpty()) h.put("X-MCP-Toolsets", toolsets);
        return h;
    }

    /** GitHub tools that are not read-only are never offered, even if the server lists them. */
    @Override
    public boolean readOnly() {
        return true;
    }

    /** The toolsets sent in X-MCP-Toolsets (comma-separated; empty for GitHub's default). */
    public String toolsets() {
        return toolsets;
    }

    @Override
    public String toolPrefix() {
        return "github_";
    }

    public String redirectUri() {
        return redirectUri;
    }

    public String authorizationUrl(String state, String codeVerifier) {
        requireConfigured();
        return UriComponentsBuilder.fromUriString(AUTHORIZE_URL)
                .queryParam("client_id", clientId)
                .queryParam("redirect_uri", redirectUri)
                .queryParam("scope", scopes)
                .queryParam("state", state)
                .queryParam("code_challenge", OAuthSupport.s256(codeVerifier))
                .queryParam("code_challenge_method", "S256")
                .queryParam("allow_signup", "false")
                .encode()
                .build()
                .toUriString();
    }

    public Tokens exchangeCode(String code, String codeVerifier) {
        requireConfigured();
        MultiValueMap<String, String> form = clientForm();
        form.add("code", code);
        form.add("redirect_uri", redirectUri);
        form.add("code_verifier", codeVerifier);
        Tokens t = parseTokens(post(form), null);
        // The token response has no identity: ask the API who signed in.
        String login = login(t.accessToken());
        return new Tokens(t.accessToken(), t.refreshToken(), t.expiresAt(), login, login);
    }

    @Override
    public Tokens refresh(Tokens current) {
        if (current.refreshToken() == null) {
            // Non-expiring token (the app doesn't use expiring tokens): nothing to refresh.
            return current.withExpiry(Instant.MAX);
        }
        MultiValueMap<String, String> form = clientForm();
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", current.refreshToken());
        return parseTokens(post(form), current);
    }

    /** Revokes the user's authorization of this app (DELETE /applications/{client_id}/grant). */
    @Override
    public void revoke(Tokens tokens) {
        if (tokens == null || tokens.accessToken() == null || !isConfigured()) return;
        try {
            String basic = Base64.getEncoder().encodeToString(
                    (clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8));
            http.method(org.springframework.http.HttpMethod.DELETE)
                    .uri(API_URL + "/applications/{id}/grant", clientId)
                    .header(HttpHeaders.AUTHORIZATION, "Basic " + basic)
                    .header(HttpHeaders.ACCEPT, "application/vnd.github+json")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(json.createObjectNode().put("access_token", tokens.accessToken()).toString())
                    .retrieve()
                    .toBodilessEntity();
        } catch (Exception e) {
            log.debug("GitHub token revocation failed: {}", e.getMessage());
        }
    }

    private void requireConfigured() {
        if (!isConfigured()) {
            throw new IllegalStateException("GitHub is not set up: add GITHUB_CLIENT_ID and GITHUB_CLIENT_SECRET to .env");
        }
    }

    private MultiValueMap<String, String> clientForm() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
        return form;
    }

    /** POSTs to the token endpoint, asking for JSON, and turns an {@code "error"} field into an exception. */
    private JsonNode post(MultiValueMap<String, String> form) {
        String body = http.post().uri(TOKEN_URL)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .accept(MediaType.APPLICATION_JSON)
                .body(form)
                .retrieve()
                .body(String.class);
        JsonNode res = read(body);
        if (res.hasNonNull("error")) {
            String error = res.path("error").asText();
            log.info("GitHub token request failed: {} ({})", error, res.path("error_description").asText(""));
            if (REAUTH_ERRORS.contains(error)) throw new ReauthorizationRequired(serviceName());
            throw new IllegalStateException("GitHub error: " + error);
        }
        return res;
    }

    private Tokens parseTokens(JsonNode t, Tokens previous) {
        String access = t.path("access_token").asText(null);
        if (access == null) throw new IllegalStateException("GitHub returned no access token");
        long expiresIn = t.path("expires_in").asLong(0);
        return new Tokens(
                access,
                t.path("refresh_token").asText(previous != null ? previous.refreshToken() : null),
                expiresIn > 0 ? Instant.now().plusSeconds(expiresIn) : Instant.MAX,
                previous != null ? previous.workspaceName() : "GitHub",
                previous != null ? previous.userId() : null);
    }

    // ------------------------------------------------------------------ personal access tokens

    /**
     * "Connect GitHub with a token": checks a personal access token (classic or fine-grained) with
     * GitHub and returns a connection that uses it. Needs no OAuth App, so it works without
     * GITHUB_CLIENT_ID / GITHUB_CLIENT_SECRET. The token is never refreshed or revoked by the app;
     * the user manages it on GitHub.
     *
     * @throws IllegalArgumentException if the token is malformed or GitHub rejects it
     */
    public McpConnection personalTokenConnection(String token) {
        String t = token == null ? "" : token.strip();
        if (t.isEmpty() || t.length() > 400 || !t.matches("[A-Za-z0-9_]+")) {
            throw new IllegalArgumentException("That doesn't look like a GitHub token (they start with ghp_ or github_pat_).");
        }
        JsonNode me;
        try {
            me = user(t);
        } catch (HttpClientErrorException.Unauthorized e) {
            throw new IllegalArgumentException("GitHub rejected this token: it is wrong, expired or revoked.");
        }
        String login = me.path("login").asText("");
        if (login.isEmpty()) throw new IllegalArgumentException("GitHub did not accept this token as a user token.");
        return new McpConnection(personalTokens, new Tokens(t, null, Instant.MAX, login, login));
    }

    /** Same MCP server and read-only settings as OAuth, but nothing to refresh or revoke. */
    private final TokenSource personalTokens = new TokenSource() {
        @Override public String serviceName() { return GitHubOAuthService.this.serviceName(); }
        @Override public String mcpUrl() { return GitHubOAuthService.this.mcpUrl(); }
        @Override public Map<String, String> mcpHeaders() { return GitHubOAuthService.this.mcpHeaders(); }
        @Override public String toolPrefix() { return GitHubOAuthService.this.toolPrefix(); }
        @Override public boolean readOnly() { return true; }
        @Override public Tokens refresh(Tokens current) { return current.withExpiry(Instant.MAX); }
        @Override public void revoke(Tokens tokens) { /* the user's own token: they revoke it on GitHub */ }
    };

    /** GET /user with a token. */
    private JsonNode user(String accessToken) {
        return read(http.get().uri(API_URL + "/user")
                .header(HttpHeaders.AUTHORIZATION, "Bearer " + accessToken)
                .header(HttpHeaders.ACCEPT, "application/vnd.github+json")
                .retrieve()
                .body(String.class));
    }

    private String login(String accessToken) {
        try {
            return user(accessToken).path("login").asText("GitHub");
        } catch (Exception e) {
            log.debug("could not read the GitHub user: {}", e.getMessage());
            return "GitHub";
        }
    }

    private JsonNode read(String body) {
        try {
            return json.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new IllegalStateException("Could not parse GitHub's response", e);
        }
    }
}
