package com.example.notionagent.auth;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.util.UriComponentsBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;

/**
 * OAuth 2.0 (authorization code + PKCE) against Notion's hosted MCP server.
 * The app registers itself through dynamic client registration and saves the registration to
 * disk, one per redirect URI, because registering again would orphan existing sign-ins.
 */
@Service
public class NotionOAuthService implements TokenSource {

    private static final Logger log = LoggerFactory.getLogger(NotionOAuthService.class);

    /** Notion's hosted MCP server. Overridable (notion.mcp-url). */
    public static final String DEFAULT_MCP_BASE_URL = "https://mcp.notion.com";

    private final String mcpBaseUrl;
    private final String mcpResource;
    private final String authorizeUrl;
    private final String tokenUrl;
    private final String registerUrl;

    private final RestClient http = RestClient.create();
    private final ObjectMapper json = new ObjectMapper();
    private final String redirectUri;
    private final Path registrationFile;

    private volatile String clientId;
    private volatile String clientSecret; // null for a public client

    public NotionOAuthService(@Value("${app.base-url}") String baseUrl,
                              @Value("${app.data-dir}") String dataDir,
                              @Value("${notion.mcp-url:" + DEFAULT_MCP_BASE_URL + "}") String mcpBaseUrl) {
        this.redirectUri = baseUrl.replaceAll("/+$", "") + "/oauth/callback";
        this.registrationFile = Path.of(dataDir, "notion-mcp-client.json");
        this.mcpBaseUrl = mcpBaseUrl.replaceAll("/+$", "");
        this.mcpResource = this.mcpBaseUrl + "/mcp";
        this.authorizeUrl = this.mcpBaseUrl + "/authorize";
        this.tokenUrl = this.mcpBaseUrl + "/token";
        this.registerUrl = this.mcpBaseUrl + "/register";
    }

    @Override
    public String serviceName() {
        return "Notion";
    }

    @Override
    public String mcpUrl() {
        return mcpResource;
    }

    public String redirectUri() {
        return redirectUri;
    }

    // ------------------------------------------------------------------ flow

    public String authorizationUrl(String state, String codeVerifier) {
        ensureRegistered();
        return UriComponentsBuilder.fromUriString(authorizeUrl)
                .queryParam("response_type", "code")
                .queryParam("client_id", clientId)
                .queryParam("redirect_uri", redirectUri)
                .queryParam("state", state)
                .queryParam("code_challenge", OAuthSupport.s256(codeVerifier))
                .queryParam("code_challenge_method", "S256")
                .queryParam("resource", mcpResource)
                .queryParam("prompt", "consent")
                .encode()
                .build()
                .toUriString();
    }

    public Tokens exchangeCode(String code, String codeVerifier) {
        MultiValueMap<String, String> form = baseForm();
        form.add("grant_type", "authorization_code");
        form.add("code", code);
        form.add("redirect_uri", redirectUri);
        form.add("code_verifier", codeVerifier);
        return parseTokens(postToken(form), null);
    }

    @Override
    public Tokens refresh(Tokens current) {
        MultiValueMap<String, String> form = baseForm();
        form.add("grant_type", "refresh_token");
        form.add("refresh_token", current.refreshToken());
        try {
            return parseTokens(postToken(form), current);
        } catch (RestClientResponseException e) {
            if (e.getResponseBodyAsString().contains("invalid_grant")) {
                log.info("Notion rejected the refresh token: {} {}", e.getStatusCode(), e.getResponseBodyAsString());
                throw new ReauthorizationRequired(serviceName());
            }
            throw e;
        }
    }

    @Override
    public void revoke(Tokens tokens) {
        if (tokens == null || tokens.refreshToken() == null) return;
        try {
            MultiValueMap<String, String> form = baseForm();
            form.remove("resource");
            form.add("token", tokens.refreshToken());
            form.add("token_type_hint", "refresh_token");
            postToken(form); // Notion's revocation_endpoint is its token endpoint
        } catch (Exception e) {
            log.debug("Notion token revocation failed: {}", e.getMessage());
        }
    }

    private MultiValueMap<String, String> baseForm() {
        ensureRegistered();
        MultiValueMap<String, String> form = new LinkedMultiValueMap<>();
        form.add("client_id", clientId);
        if (clientSecret != null) form.add("client_secret", clientSecret);
        form.add("resource", mcpResource);
        return form;
    }

    private JsonNode postToken(MultiValueMap<String, String> form) {
        String body = http.post().uri(tokenUrl)
                .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                .body(form)
                .retrieve()
                .body(String.class);
        return read(body == null || body.isBlank() ? "{}" : body);
    }

    private Tokens parseTokens(JsonNode t, Tokens previous) {
        String access = t.path("access_token").asText(null);
        if (access == null) throw new IllegalStateException("Notion returned no access token");
        long expiresIn = t.path("expires_in").asLong(3600);
        // Refresh responses omit identity fields: keep the ones from sign-in.
        return new Tokens(
                access,
                t.path("refresh_token").asText(previous != null ? previous.refreshToken() : null),
                Instant.now().plusSeconds(expiresIn),
                t.path("workspace_name").asText(previous != null ? previous.workspaceName() : "Notion"),
                t.path("user_id").asText(previous != null ? previous.userId() : null));
    }

    // ------------------------------------------------------------------ client registration

    /**
     * Loads or creates the OAuth client for the current redirect URI. The file keeps one client per
     * redirect URI (e.g. http://localhost:8080 and https://localhost:8443), so switching between
     * them doesn't orphan sign-ins. The older single-client format is still read.
     */
    private synchronized void ensureRegistered() {
        if (clientId != null) return;
        try {
            ObjectNode clients = json.createObjectNode();
            if (Files.exists(registrationFile)) {
                JsonNode saved = read(Files.readString(registrationFile));
                if (saved.has("clients")) {
                    clients = (ObjectNode) saved.get("clients");
                } else if (saved.has("redirect_uri")) { // old format: a single client
                    clients.set(saved.path("redirect_uri").asText(), saved);
                }
                JsonNode mine = clients.get(redirectUri);
                if (mine != null && !mine.path("client_id").asText("").isEmpty()) {
                    clientId = mine.path("client_id").asText();
                    clientSecret = mine.path("client_secret").asText(null);
                    return;
                }
            }
            log.info("Registering an OAuth client with Notion MCP for {}", redirectUri);
            ObjectNode req = json.createObjectNode();
            req.put("client_name", "Notion Agent");
            req.set("redirect_uris", json.valueToTree(List.of(redirectUri)));
            req.set("grant_types", json.valueToTree(List.of("authorization_code", "refresh_token")));
            req.set("response_types", json.valueToTree(List.of("code")));
            req.put("token_endpoint_auth_method", "client_secret_post");

            JsonNode res = read(http.post().uri(registerUrl)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(req.toString())
                    .retrieve()
                    .body(String.class));
            clientId = res.path("client_id").asText();
            clientSecret = res.path("client_secret").asText(null);

            clients.set(redirectUri, json.createObjectNode()
                    .put("client_id", clientId)
                    .put("client_secret", clientSecret)
                    .put("redirect_uri", redirectUri));
            ObjectNode save = json.createObjectNode();
            save.set("clients", clients);
            Files.createDirectories(registrationFile.toAbsolutePath().getParent());
            Files.writeString(registrationFile, save.toPrettyString());
            log.info("Registered OAuth client with Notion MCP ({})", registrationFile);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read/write " + registrationFile, e);
        }
    }

    private JsonNode read(String s) {
        try {
            return json.readTree(s);
        } catch (Exception e) {
            throw new IllegalStateException("Could not parse JSON from Notion", e);
        }
    }
}
