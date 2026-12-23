package com.example.notionagent.live;

import com.example.notionagent.auth.GitHubOAuthService;
import com.example.notionagent.auth.McpConnection;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * "Connect GitHub with a token" against the REAL GitHub API: the same check the UI's token form
 * runs. Needs no OAuth App; the last test needs GITHUB_TOKEN (skipped otherwise).
 * Run with: ./mvnw test -Plive -Dtest=GitHubTokenLiveTest
 */
@Tag("live")
class GitHubTokenLiveTest {

    /** Configured like the app, but with no OAuth App: tokens are the only way in. */
    private static GitHubOAuthService tokenOnly() throws Exception {
        Properties p = LiveLogin.appProperties();
        return new GitHubOAuthService("https://localhost:8443", "", "",
                Arrays.asList(p.getProperty("github.scopes").split(",")),
                p.getProperty("github.mcp-url"),
                Arrays.asList(p.getProperty("github.toolsets", "").split(",")));
    }

    @Test
    void malformedTokenIsRejectedWithoutCallingGitHub() throws Exception {
        GitHubOAuthService github = tokenOnly();
        for (String bad : List.of("", "   ", "ghp_has spaces", "ghp_<script>", "x".repeat(500))) {
            assertThatThrownBy(() -> github.personalTokenConnection(bad))
                    .as("token %s", bad)
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("doesn't look like a GitHub token");
        }
    }

    @Test
    void tokenGitHubDoesNotKnowIsRejected() throws Exception {
        assertThatThrownBy(() -> tokenOnly().personalTokenConnection("ghp_" + "0".repeat(36)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("GitHub rejected this token");
    }

    @Test
    void realTokenConnectsWithoutAnOAuthApp() throws Exception {
        String pat = LiveLogin.githubPersonalToken();
        assumeTrue(pat != null, "GITHUB_TOKEN not set in env or .env");
        GitHubOAuthService github = tokenOnly();
        assertThat(github.isConfigured()).as("no OAuth App in this test").isFalse();

        McpConnection conn = github.personalTokenConnection("  " + pat + "\n"); // pasted with whitespace
        try {
            System.out.println("[live] token belongs to " + conn.workspaceName());
            assertThat(conn.workspaceName()).isNotBlank().isNotEqualTo("GitHub");
            assertThat(conn.listTools()).isNotEmpty()
                    .anyMatch(t -> t.name().equals("github_issue_read"))
                    .anyMatch(t -> t.name().equals("github_pull_request_read"));
            conn.signOut(); // must not try to revoke the user's own token
        } finally {
            conn.close();
        }
    }
}
