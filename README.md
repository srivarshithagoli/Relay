# Notion Agent (Spring Boot + Groq + Notion MCP + Slack MCP + GitHub MCP)

A chat agent that answers questions from your Notion workspace and, optionally, your Slack and GitHub.
Users click **Sign in with Notion**, pick the pages to share, optionally **Connect Slack** / **Connect GitHub**, and chat. It uses:

- **Notion's hosted MCP server** (`https://mcp.notion.com/mcp`) for all Notion access. Sign-in is
  OAuth 2.0 with PKCE against that server, and the app registers itself automatically through
  dynamic client registration.
- **The official MCP Java SDK** (`io.modelcontextprotocol.sdk:mcp`), so this server is the MCP client.
  Users' Notion tokens stay on this server and are never sent to Groq or the browser.
- **Groq** (OpenAI-compatible API, default model `openai/gpt-oss-120b`) as the LLM, with a
  tool-calling loop: Notion's MCP tools are offered to the model as functions.

By default the agent may only use Notion's read-only tools (search, fetch, query data sources,
comments, users and so on). The allowlist is `agent.allowed-tools` in `application.properties`;
set it to `*` to allow every tool, including ones that create, edit and delete pages.

## Setup

1. Put your Groq key in `.env` (template in `.env.example`; loaded by `springboot4-dotenv`):

```
GROQ_API_KEY=gsk_...
```

You can give several keys separated by commas (`GROQ_API_KEY=gsk_aaa,gsk_bbb`). The app uses
one until Groq rate-limits it (per minute or per day), or rejects it, then moves to the next,
and only waits once every key is limited. Keys are never logged: the log says "key 2 of 3".
`./mvnw test -Plive -Dtest=GroqKeysLiveTest` checks every key and the switching.

2. Run `./mvnw spring-boot:run`, open http://localhost:8080 and click **Sign in with Notion**.

On first sign-in, the app registers itself with Notion and saves the registration in
`data/notion-mcp-client.json`. Keep that file: registering again would orphan existing sign-ins.

### Deploying somewhere other than localhost

Set `APP_BASE_URL` (e.g. `https://notion-agent.example.com`). Notion redirects to
`$APP_BASE_URL/oauth/callback`. Changing it registers a new client automatically.
Serve it over HTTPS.

## Local model instead of Groq (optional)

For testing without Groq's limits, the app can use a model on your own machine through any
OpenAI-compatible server with tool calling. With llama.cpp (6 GB of VRAM is enough for a 4B model):

```
llama-server -hf Qwen/Qwen3-4B-GGUF:Q4_K_M --jinja -c 16384 -ngl 99 --port 8081
./start.sh --local            # or: ./start.sh --local --https
```

`--jinja` is required for tool calls; `-c 16384` is the context size the limits in
`application-local.properties` are made for (Notion's and GitHub's tool definitions alone take
about 8000 tokens). For Ollama, set `LOCAL_LLM_URL=http://localhost:11434/v1` and
`LOCAL_LLM_MODEL=qwen3:4b` (its context length must be raised to 16384 too). Small models are
much weaker than Groq's at multi-step tool use; simple questions work best. Going back to Groq is
just `./start.sh` without `--local`.

Check the setup with `LLM=local ./mvnw test -Plive -Dtest=LocalLlmLiveTest` (server reachable,
context size, tool calls). With `LLM=local`, the other live tests run the agent on the local model.

## Slack (optional, read-only)

After signing in with Notion, users can click **Connect Slack**. The agent then also uses
Slack's hosted MCP server (`https://mcp.slack.com/mcp`) with the user's own Slack token, and
only read-only scopes are requested (`slack.scopes`), so it can search and read messages,
channels, threads, files and people, but never post. Note that Slack messages the agent reads
are sent to the LLM (Groq) to answer the question, including private channels and DMs the
user can see; remove scopes in `slack.scopes` to limit that.

Slack has no dynamic client registration, so you create a Slack app once:

1. https://api.slack.com/apps → **Create New App** → **From scratch** → pick your workspace.
   Keep it an internal app (unlisted distributed apps can't use Slack's MCP server).
2. **Agents** (sidebar) → turn on **Slack Model Context Protocol (MCP) Server**.
3. **OAuth & Permissions** → **Redirect URLs** → add `https://localhost:8443/oauth/slack/callback`
   (and `$APP_BASE_URL/oauth/slack/callback` for a deployment). Slack only accepts https.
4. **OAuth & Permissions** → **User Token Scopes** → add every scope in `slack.scopes` in
   `application.properties`. Don't enable PKCE.
5. Optional: turn on **token rotation** (12-hour access tokens with refresh tokens).
6. **Basic Information** → copy the **Client ID** and **Client Secret** into `.env`:
   `SLACK_CLIENT_ID=...` and `SLACK_CLIENT_SECRET=...`.

Then run `./start.sh --https` and open https://localhost:8443 (accept the self-signed
certificate warning once). `--https` creates `data/localhost.p12` the first time.

## GitHub (optional, read-only)

After signing in with Notion, users can click **Connect GitHub**. The agent then also uses
GitHub's remote MCP server with the user's own GitHub token, so it can read repositories, files,
commits, **issues** (with comments), **pull requests** (with files, diffs, reviews and checks),
workflow runs, notifications and discussions, everything the user can see on GitHub.

Read-only is enforced three times: the app connects to the server's `/readonly` endpoint, sends
`X-MCP-Readonly: true`, and hides and refuses any tool GitHub marks as not read-only. Which tool
groups are loaded is `github.toolsets` (sent as `X-MCP-Toolsets`); which of their tools the model
may call is the `github_*` part of `agent.allowed-tools`. Every tool definition costs tokens on
every request: on Groq's free tier (8000 tokens/min) trim that list if you hit rate limits.
As with Slack, what the agent reads (including private repositories) is sent to Groq.

There are two ways to connect, and the first needs nothing in `.env`:

- **With a token (no setup):** the user clicks **Connect GitHub** → pastes a personal access
  token (create one at https://github.com/settings/personal-access-tokens/new; read-only access
  to the repositories you want is enough). The app checks it with GitHub, keeps it only in the
  server-side session (never on disk, never in the browser after submitting), and forgets it on
  sign-out. It is never revoked by the app: users delete it on GitHub when they no longer want it.
- **With "Connect GitHub" OAuth:** a one-click sign-in, shown when the server has a GitHub OAuth
  App configured. The token form stays available as "Use a token".

GitHub has no dynamic client registration, so for OAuth you create an OAuth App once:

1. https://github.com/settings/developers → **OAuth Apps** → **New OAuth App**.
2. **Authorization callback URL**: `https://localhost:8443/oauth/github/callback`
   (or `$APP_BASE_URL/oauth/github/callback` for a deployment).
3. Copy the **Client ID**, generate a **client secret**, and put both in `.env`:
   `GITHUB_CLIENT_ID=...` and `GITHUB_CLIENT_SECRET=...`.

Then run `./start.sh --https` and open https://localhost:8443. GitHub has no read-only OAuth
scope for private repositories (`repo` is read/write), which is why the app relies on the MCP
server's read-only mode. Organizations with OAuth App access restrictions must approve the app.

## Testing against the real services

`./mvnw test -Plive` runs live tests against the real Notion MCP server, Slack MCP server and
Groq (`src/test/java/.../live`). Nothing is faked. The first run prints sign-in URLs (also
opened in the browser) and waits for you to approve; Notion redirects to
`http://localhost:8080`, Slack to `https://localhost:8443`, so stop the app first. Tokens are
saved in `data/live-test-*-tokens.json` (git-ignored, mode 600) so later runs need no browser;
delete them to sign in again. The Slack tests are skipped unless `SLACK_CLIENT_ID` and
`SLACK_CLIENT_SECRET` are set. Plain `./mvnw test` skips the live tests.

`./mvnw test -Plive -Dtest=GitHubTokenLiveTest` checks the token form's validation against the
real GitHub API with no credentials at all (and connects with `GITHUB_TOKEN` if it is set).

GitHub (`./mvnw test -Plive -Dtest=GitHubMcpLiveTest`) needs one of these, as environment
variables or in `.env`; for example, without touching `.env`:
`GITHUB_TOKEN=ghp_... ./mvnw test -Plive -Dtest=GitHubMcpLiveTest`

- `GITHUB_TOKEN=` a personal access token (read access is enough). This is the quickest option:
  no browser, and the token is never written to disk.
- `GITHUB_CLIENT_ID` / `GITHUB_CLIENT_SECRET`: the real OAuth sign-in. The browser opens on the
  first run, like Slack.

The tests read real issues and pull requests from `GITHUB_TEST_REPO` (default
`github/github-mcp-server`) and check that:

- only read-only tools are offered and write tools are refused;
- every `github_*` tool in `agent.allowed-tools` still exists on GitHub;
- issues (with comments), pull requests (with files and reviews), files, commits and workflow
  runs can be read;
- tokens refresh (OAuth with expiring tokens only);
- the full agent (Notion + GitHub + Groq) answers questions about an issue and a pull request.

## How sign-in and sessions work

- `/oauth/login` creates a state value and a PKCE verifier, then redirects to Notion.
- `/oauth/callback` checks the state, exchanges the code for tokens and stores them in the
  **server-side HTTP session**. The browser only gets the session cookie (HttpOnly, SameSite=Lax).
- Access tokens (about 8 h) are refreshed automatically before they expire. If Notion rejects the
  refresh token, the user is asked to sign in again.
- Sessions, and with them chat history and tokens, are kept in memory. Restarting the app signs
  everyone out. Sessions expire after 24 h idle (`server.servlet.session.timeout`).
- **Sign out** revokes the token with Notion and ends the session.

Notion's limits: workspace guests can't connect, and calls count against Notion's API rate limits
(about 180 requests/min per connection, or 600 on Business/Enterprise plans).

## API

| Method | Path | |
|---|---|---|
| GET | `/oauth/login` | Start "Sign in with Notion" |
| GET | `/oauth/callback` | OAuth redirect target |
| POST | `/oauth/logout` | Sign out (Notion and Slack) |
| GET | `/oauth/slack/login` | Connect Slack (after Notion sign-in) |
| GET | `/oauth/slack/callback` | Slack OAuth redirect target |
| POST | `/oauth/slack/logout` | Disconnect Slack |
| GET | `/oauth/github/login` | Connect GitHub (after Notion sign-in) |
| GET | `/oauth/github/callback` | GitHub OAuth redirect target |
| POST | `/oauth/github/token` | `{"token":"ghp_…"}` → `{"githubUser":"…"}`: connect GitHub with a personal access token |
| POST | `/oauth/github/logout` | Disconnect GitHub |
| GET | `/api/me` | `{"signedIn":true,"workspace":"…","slackAvailable":true,"slackConnected":true,"slackWorkspace":"…","githubAvailable":true,"githubTokenAvailable":true,"githubConnected":true,"githubUser":"…"}` |
| POST | `/api/chat` | `{"message":"…"}` → `{"reply":"…"}` (uses the session cookie) |
| DELETE | `/api/chat` | Start a new chat |

## Layout

- `auth/NotionOAuthService.java`: Notion client registration, PKCE, token exchange, refresh and revocation
- `auth/SlackOAuthService.java`: Slack OAuth (client ID/secret), token exchange, refresh and revocation
- `auth/GitHubOAuthService.java`: GitHub OAuth App (PKCE), token exchange, refresh, revocation, read-only MCP headers
- `auth/McpConnection.java`: one user's connection to one MCP server (tokens kept fresh, MCP client)
- `auth/UserSession.java`: one signed-in user (Notion, optional Slack and GitHub, chat history)
- `auth/AuthController.java`: Notion sign-in, Slack connect, sign-out and `/api/me`
- `agent/ChatAgent.java`: the Groq tool-calling loop over the Notion, Slack and GitHub MCP tools
- `agent/CombinedTools.java`: Notion's, Slack's and GitHub's tools as one set, routing each call
- `llm/GroqChatModel.java`: Groq client (retries rate limits and malformed tool calls)
- `web/ChatController.java`: the chat API
- `resources/static/index.html`: the UI
