package com.example.notionagent.auth;

import java.time.Instant;

/**
 * OAuth tokens for one user and one service (Notion or Slack). Kept on the server only.
 *
 * @param refreshToken  null if the service issued none (e.g. Slack without token rotation)
 * @param expiresAt     {@link Instant#MAX} if the access token does not expire
 * @param workspaceName display name of the Notion workspace or Slack team
 */
public record Tokens(String accessToken, String refreshToken, Instant expiresAt,
                     String workspaceName, String userId) {

    public Tokens withExpiry(Instant expiresAt) {
        return new Tokens(accessToken, refreshToken, expiresAt, workspaceName, userId);
    }
}
