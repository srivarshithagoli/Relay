package com.example.notionagent.live;

import com.example.notionagent.auth.GitHubOAuthService;
import com.example.notionagent.auth.McpConnection;
import com.example.notionagent.auth.NotionOAuthService;
import com.example.notionagent.auth.OAuthSupport;
import com.example.notionagent.auth.ReauthorizationRequired;
import com.example.notionagent.auth.SlackOAuthService;
import com.example.notionagent.auth.TokenSource;
import com.example.notionagent.auth.Tokens;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.time.Instant;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/**
 * Real sign-ins to Notion's, Slack's and GitHub's hosted MCP servers for the live tests.
 * GitHub can also use a personal access token (GITHUB_TOKEN) instead of the browser sign-in.
 *
 * <p>First run: prints a sign-in URL (also written to target/&lt;service&gt;-login-url.txt and opened
 * with xdg-open) and waits up to 5 minutes for the redirect: Notion to http://localhost:8080,
 * Slack and GitHub to https://localhost:8443 (Slack only allows https; accept the self-signed
 * certificate warning once). Those ports must be free (stop the app first).
 *
 * <p>Tokens are saved to data/live-test-&lt;service&gt;-tokens.json (git-ignored, mode 600); later
 * runs refresh from that file without a browser. Delete the file to sign in again.
 */
final class LiveLogin {

    static final Path PROJECT = Path.of(System.getProperty("user.dir"));
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TLS_PASSWORD = "notion-agent-local";

    private LiveLogin() {}

    // ------------------------------------------------------------------ services

    static NotionOAuthService notionOAuth() {
        // Same base URL and data dir as the app, so the existing client registration is reused.
        return new NotionOAuthService("http://localhost:8080", PROJECT.resolve("data").toString(),
                NotionOAuthService.DEFAULT_MCP_BASE_URL);
    }

    /** Null when SLACK_CLIENT_ID / SLACK_CLIENT_SECRET aren't set. */
    static SlackOAuthService slackOAuth() throws Exception {
        String id = env("SLACK_CLIENT_ID", "");
        String secret = env("SLACK_CLIENT_SECRET", "");
        if (id.isEmpty() || secret.isEmpty()) return null;
        List<String> scopes = Arrays.asList(appProperties().getProperty("slack.scopes").split(","));
        return new SlackOAuthService("https://localhost:8443", id, secret, scopes, "https://mcp.slack.com/mcp");
    }

    /**
     * GitHub for the live tests, configured like the app (scopes, MCP URL, toolsets). Null when
     * neither GITHUB_TOKEN nor GITHUB_CLIENT_ID / GITHUB_CLIENT_SECRET is set. Same https base URL
     * as Slack.
     */
    static GitHubOAuthService githubOAuth() throws Exception {
        String id = env("GITHUB_CLIENT_ID", "");
        String secret = env("GITHUB_CLIENT_SECRET", "");
        if (githubPersonalToken() == null && (id.isEmpty() || secret.isEmpty())) return null;
        Properties p = appProperties();
        return new GitHubOAuthService("https://localhost:8443", id, secret,
                Arrays.asList(p.getProperty("github.scopes").split(",")),
                p.getProperty("github.mcp-url"),
                Arrays.asList(p.getProperty("github.toolsets", "").split(",")));
    }

    /** GITHUB_TOKEN (a personal access token), or null. */
    static String githubPersonalToken() {
        String t = env("GITHUB_TOKEN", "");
        return t.isEmpty() ? null : t;
    }

    /**
     * Signs in to GitHub: with GITHUB_TOKEN if set (no browser, nothing saved), else through the
     * OAuth App like the app does (browser on the first run, tokens saved for later runs).
     */
    static McpConnection github(GitHubOAuthService oauth) throws Exception {
        String pat = githubPersonalToken();
        if (pat != null) {
            McpConnection c = oauth.personalTokenConnection(pat); // same path as the UI's token form
            System.out.println("[live] Using GITHUB_TOKEN for GitHub: " + c.workspaceName());
            return c;
        }
        return connect(oauth, tokenFile("github"), true, state -> {
            String verifier = OAuthSupport.randomToken() + OAuthSupport.randomToken();
            return new Flow(oauth.authorizationUrl(state, verifier), code -> oauth.exchangeCode(code, verifier));
        });
    }

    static McpConnection notion(NotionOAuthService oauth) throws Exception {
        return connect(oauth, tokenFile("notion"), false, state -> {
            String verifier = OAuthSupport.randomToken() + OAuthSupport.randomToken();
            return new Flow(oauth.authorizationUrl(state, verifier), code -> oauth.exchangeCode(code, verifier));
        });
    }

    static McpConnection slack(SlackOAuthService oauth) throws Exception {
        return connect(oauth, tokenFile("slack"), true,
                state -> new Flow(oauth.authorizationUrl(state), oauth::exchangeCode));
    }

    /** Saves the connection's current tokens (they may have been refreshed during the tests). */
    static void save(McpConnection conn) throws Exception {
        if (conn.tokens().accessToken().equals(githubPersonalToken())) return; // never copy GITHUB_TOKEN to disk
        save(tokenFile(conn.serviceName().toLowerCase()), conn.tokens());
    }

    // ------------------------------------------------------------------ sign-in

    private record Flow(String url, Function<String, Tokens> exchange) {}

    private static Path tokenFile(String service) {
        Path p = PROJECT.resolve("data/live-test-" + service + "-tokens.json");
        // Older runs saved Notion's tokens here:
        Path legacy = PROJECT.resolve("data/live-test-tokens.json");
        if (service.equals("notion") && !Files.exists(p) && Files.exists(legacy)) {
            try {
                Files.move(legacy, p);
            } catch (Exception ignored) {
                return legacy;
            }
        }
        return p;
    }

    private static McpConnection connect(TokenSource oauth, Path file, boolean https,
                                         Function<String, Flow> flow) throws Exception {
        String service = oauth.serviceName();
        Tokens saved = load(file);
        if (saved != null) {
            try {
                Tokens fresh = saved.refreshToken() == null ? saved : oauth.refresh(saved);
                save(file, fresh); // refresh tokens rotate: save the new one right away
                System.out.println("[live] Reused saved " + service + " sign-in: " + fresh.workspaceName());
                return new McpConnection(oauth, fresh);
            } catch (ReauthorizationRequired e) {
                System.out.println("[live] Saved " + service + " sign-in no longer valid; signing in again.");
            }
        }
        String state = OAuthSupport.randomToken();
        Flow f = flow.apply(state);
        String code = waitForCode(service, f.url(), state, https);
        Tokens tokens = f.exchange().apply(code);
        save(file, tokens);
        System.out.println("[live] Signed in to " + service + ": " + tokens.workspaceName());
        return new McpConnection(oauth, tokens);
    }

    /** Opens the sign-in URL and waits for the redirect to the local callback. */
    private static String waitForCode(String service, String url, String state, boolean https) throws Exception {
        String redirect = queryParams(URI.create(url).getRawQuery()).get("redirect_uri");
        URI cb = URI.create(redirect);
        CompletableFuture<String> code = new CompletableFuture<>();

        InetSocketAddress addr = new InetSocketAddress("localhost", cb.getPort());
        HttpServer server = https ? HttpsServer.create(addr, 0) : HttpServer.create(addr, 0);
        if (server instanceof HttpsServer s) s.setHttpsConfigurator(new HttpsConfigurator(localhostTls()));
        server.createContext(cb.getPath(), ex -> {
            Map<String, String> q = queryParams(ex.getRequestURI().getRawQuery());
            String page;
            if (q.containsKey("error")) {
                page = service + " sign-in failed: " + q.get("error");
                code.completeExceptionally(new IllegalStateException(page));
            } else if (!state.equals(q.get("state")) || q.get("code") == null) {
                page = "Invalid state or missing code.";
                code.completeExceptionally(new IllegalStateException(page));
            } else {
                page = "Signed in to " + service + " for the live tests. You can close this tab.";
                code.complete(q.get("code"));
            }
            byte[] body = ("<!DOCTYPE html><p>" + page + "</p>").getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "text/html; charset=utf-8");
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            Path urlFile = PROJECT.resolve("target/" + service.toLowerCase() + "-login-url.txt");
            Files.createDirectories(urlFile.getParent());
            Files.writeString(urlFile, url + "\n");
            System.out.println("\n[live] ===== Open this URL to sign in to " + service + " (waiting 5 min) =====\n"
                    + url + "\n[live] ==============================================================\n");
            System.out.flush();
            try {
                new ProcessBuilder("xdg-open", url).redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            } catch (Exception ignored) {
                // no desktop: the URL above is enough
            }
            return code.get(5, TimeUnit.MINUTES);
        } finally {
            server.stop(0);
        }
    }

    /** TLS for https://localhost:8443 with data/localhost.p12 (created like start.sh --https does). */
    private static SSLContext localhostTls() throws Exception {
        Path p12 = PROJECT.resolve("data/localhost.p12");
        if (!Files.exists(p12)) {
            Process p = new ProcessBuilder("keytool", "-genkeypair", "-alias", "localhost", "-keyalg", "RSA",
                    "-keysize", "2048", "-validity", "825", "-dname", "CN=localhost",
                    "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-keystore", p12.toString(),
                    "-storetype", "PKCS12", "-storepass", TLS_PASSWORD)
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (p.waitFor() != 0) throw new IllegalStateException("keytool failed to create " + p12);
        }
        KeyStore ks = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(p12)) {
            ks.load(in, TLS_PASSWORD.toCharArray());
        }
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, TLS_PASSWORD.toCharArray());
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);
        return ctx;
    }

    // ------------------------------------------------------------------ token files

    private static Tokens load(Path file) throws Exception {
        if (!Files.exists(file)) return null;
        JsonNode t = JSON.readTree(Files.readString(file));
        if (t.path("access_token").asText("").isEmpty()) return null;
        String refresh = t.path("refresh_token").asText("");
        return new Tokens(
                t.path("access_token").asText(),
                refresh.isEmpty() ? null : refresh,
                Instant.parse(t.path("expires_at").asText(Instant.EPOCH.toString())),
                t.path("workspace_name").asText(""),
                t.path("user_id").asText(null));
    }

    private static void save(Path file, Tokens t) throws Exception {
        var node = JSON.createObjectNode()
                .put("access_token", t.accessToken())
                .put("refresh_token", t.refreshToken())
                .put("expires_at", t.expiresAt().toString())
                .put("workspace_name", t.workspaceName())
                .put("user_id", t.userId());
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, node.toPrettyString());
        try {
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // non-POSIX file system
        }
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }

    // ------------------------------------------------------------------ config

    /** A setting from the environment, else from .env. */
    static String env(String name, String fallback) {
        String v = System.getenv(name);
        if (v != null && !v.isBlank()) return v.strip();
        Path dotenv = PROJECT.resolve(".env");
        if (Files.exists(dotenv)) {
            try {
                for (String line : Files.readAllLines(dotenv)) {
                    line = line.strip();
                    if (line.startsWith(name + "=")) {
                        String val = line.substring(name.length() + 1).strip().replaceAll("^[\"']|[\"']$", "");
                        if (!val.isEmpty()) return val;
                    }
                }
            } catch (Exception ignored) {
                // fall through
            }
        }
        return fallback;
    }

    /** True when the live tests should use the local model (LLM=local), as ./start.sh --local does. */
    static boolean localLlm() {
        return "local".equalsIgnoreCase(env("LLM", ""));
    }

    /**
     * application.properties from src/main/resources (allowlist, limits, scopes), with
     * application-local.properties on top when {@link #localLlm()}. ${NAME:default} placeholders
     * are resolved from the environment or .env, like Spring does.
     */
    static Properties appProperties() throws Exception {
        Properties p = new Properties();
        try (var in = Files.newInputStream(PROJECT.resolve("src/main/resources/application.properties"))) {
            p.load(in);
        }
        if (localLlm()) {
            try (var in = Files.newInputStream(PROJECT.resolve("src/main/resources/application-local.properties"))) {
                p.load(in);
            }
        }
        for (String name : p.stringPropertyNames()) p.setProperty(name, resolve(p.getProperty(name)));
        return p;
    }

    private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("\\$\\{([A-Za-z0-9_]+)(?::([^}]*))?}");

    private static String resolve(String value) {
        return PLACEHOLDER.matcher(value).replaceAll(m -> java.util.regex.Matcher.quoteReplacement(
                env(m.group(1), m.group(2) == null ? "" : m.group(2))));
    }

    /**
     * The model the app would use: the local one with LLM=local, else Groq (GROQ_API_KEY, one or
     * several keys). Null when Groq is chosen but no key is set.
     */
    static com.example.notionagent.llm.GroqChatModel chatModel(Properties p) {
        String key = p.getProperty("groq.api-key", "");
        if (key.isBlank() || key.startsWith("gsk_your")) return null;
        System.out.println("[live] model " + p.getProperty("agent.model") + " at " + p.getProperty("groq.base-url"));
        return new com.example.notionagent.llm.GroqChatModel(key, p.getProperty("groq.base-url"),
                p.getProperty("agent.model"), Integer.parseInt(p.getProperty("agent.max-tokens")));
    }

    private static Map<String, String> queryParams(String raw) {
        Map<String, String> m = new HashMap<>();
        if (raw == null) return m;
        for (String pair : raw.split("&")) {
            int i = pair.indexOf('=');
            if (i > 0) m.put(URLDecoder.decode(pair.substring(0, i), StandardCharsets.UTF_8),
                    URLDecoder.decode(pair.substring(i + 1), StandardCharsets.UTF_8));
        }
        return m;
    }
}
