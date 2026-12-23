package com.example.notionagent.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.Instant;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * "Connect Slack": OAuth for Slack's hosted MCP server (https://mcp.slack.com/mcp), which acts
 * with the signed-in user's own user token. Slack has no dynamic client registration, so this
 * uses a Slack app's client ID and secret (SLACK_CLIENT_ID / SLACK_CLIENT_SECRET).
 *
 * <p>Slack answers API errors with HTTP 200 and {@code "ok": false}. Access tokens only expire,
 * and refresh tokens only exist, when token rotation is turned on for the Slack app.
 */
@Service
public class SlackOAuthService implements TokenSource {

    private static final Logger log = LoggerFactory.getLogger(SlackOAuthService.class);
    private static final String AUTHORIZE_URL = "https://slack.com/oauth/v2_user/authorize";
    private static final String TOKEN_URL = "https://slack.com/api/oauth.v2.user.access";
    /** Documented for refreshing user tokens too ("whether bot or user"). */
    private static final String REFRESH_URL = "https://slack.com/api/oauth.v2.access";
    private static final String REVOKE_URL = "https://slack.com/api/auth.revoke";
    /** Slack errors after which only a new sign-in helps. */
    private static final Set<String> REAUTH_ERRORS = Set.of(
            "invalid_refresh_token", "token_revoked", "token_expired", "invalid_auth", "account_inactive");

    private final RestClient http = RestClient.create();
    private final ObjectMapper json = new ObjectMapper();
    private final String clientId;
    private final String clientSecret;
    private final String redirectUri;
    private final String scopes;
    private final String mcpUrl;

    public SlackOAuthService(@Value("${app.base-url}") String baseUrl,
                             @Value("${slack.client-id:}") String clientId,
                             @Value("${slack.client-secret:}") String clientSecret,
                             @Value("${slack.scopes}") List<String> scopes,
                             @Value("${slack.mcp-url:https://mcp.slack.com/mcp}") String mcpUrl) {
        this.clientId = clientId == null ? "" : clientId.strip();
        this.clientSecret = clientSecret == null ? "" : clientSecret.strip();
        this.redirectUri = baseUrl.replaceAll("/+$", "") + "/oauth/slack/callback";
        this.scopes = scopes.stream().map(String::strip).filter(s -> !s.isEmpty()).collect(Collectors.joining(","));
        this.mcpUrl = mcpUrl;
    }

    /** True when SLACK_CLIENT_ID and SLACK_CLIENT_SECRET are set. */
    public boolean isConfigured() {
        return !clientId.isEmpty() && !clientSecret.isEmpty();
    }

    @Override
    public String serviceName() {
        return "Slack";
    }

    @Override
    public String mcpUrl() {
        return mcpUrl;
    }

    public String redirectUri() {
        return redirectUri;
    }

    public String authorizationUrl(String state) {
        requireConfigured();
        return UriComponentsBuilder.fromUriString(AUTHORIZE_URL)
                .queryParam("client_id", clientId)
                .queryParam("scope", scopes)
                .queryParam("redirect_uri", redirectUri)
                .queryParam("state", state)
                .encode()
                .build()
                .toUriString();
    }

    public Tokens exchangeCode(String code) {
        requireConfigured();
        MultiValueMap<String, String> form = clientForm();
        form.add("code", code);
        form.add("redirect_uri", redirectUri);
        return parseTokens(post(TOKEN_URL, form), null);
    }

    @Override
    public Tokens refresh(Tokens current) {
        if (current.refreshToken() == null) {
            // Without token rotation the access token never expires; nothing to refresh.
            return current.withExpiry(Instant.MAX);
        }
        MultiValueMap<String, String> form = clientForm();
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", current.refreshToken());
        return parseTokens(post(REFRESH_URL, form), current);
    }

    @Override
    public void revoke(Tokens tokens) {
        if (tokens == null || tokens.accessToken() == null) return;
        try {
            MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
            form.add("token", tokens.accessToken());
            post(REVOKE_URL, form);
        } catch (Exception e) {
            log.debug("Slack token revocation failed: {}", e.getMessage());
        }
    }

    private void requireConfigured() {
        if (!isConfigured()) {
            throw new IllegalStateException("Slack is not set up: add SLACK_CLIENT_ID and SLACK_CLIENT_SECRET to .env");
        }
    }

    private MultiValueMap<String, String> clientForm() {
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", clientId);
        form.add("client_secret", clientSecret);
        return form;
    }

    /** POSTs a form and returns the JSON, turning {@code "ok": false} into an exception. */
    private JsonNode post(String url, MultiValueMap<String, String> form) {
        String body = http.post().uri(url)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(String.class);
        JsonNode res;
        try {
            res = json.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new IllegalStateException("Could not parse Slack's response", e);
        }
        if (!res.path("ok").asBoolean(false)) {
            String error = res.path("error").asText("unknown_error");
            log.info("Slack {} failed: {}", url.substring(url.lastIndexOf('/') + 1), error);
            if (REAUTH_ERRORS.contains(error)) throw new ReauthorizationRequired(serviceName());
            throw new IllegalStateException("Slack error: " + error);
        }
        return res;
    }

    private Tokens parseTokens(JsonNode t, Tokens previous) {
        // oauth.v2.user.access returns the user token at the top level; oauth.v2.access may
        // nest it under authed_user. Accept both.
        JsonNode src = t.hasNonNull("access_token") ? t : t.path("authed_user");
        String access = src.path("access_token").asText(null);
        if (access == null) throw new IllegalStateException("Slack returned no access token");
        long expiresIn = src.path("expires_in").asLong(0);
        String userId = src.path("user_id").asText(src.path("id").asText(null));
        return new Tokens(
                access,
                src.path("refresh_token").asText(previous != null ? previous.refreshToken() : null),
                expiresIn > 0 ? Instant.now().plusSeconds(expiresIn) : Instant.MAX,
                t.path("team").path("name").asText(previous != null ? previous.workspaceName() : "Slack"),
                userId != null ? userId : previous != null ? previous.userId() : null);
    }
}
