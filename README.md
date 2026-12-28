# Skryf

**Skryf** (Afrikaans for *"write"*) is a Cloudflare-native, Obsidian-compatible Markdown vault sync engine, personal knowledge graph, and Remote MCP server.

It keeps your notes as **plain, unmodified Markdown files** inside Cloudflare R2 (`vault/<path>`), mirrors metadata, `[[wikilinks]]`, `#tags`, and full-text search into Cloudflare D1 (`FTS5`), enriches semantic search **asynchronously** via Workers AI + Vectorize (never blocking writes), and exposes everything behind **Cloudflare's OAuth 2.1 framework (`@cloudflare/workers-oauth-provider`)** for AI agents and multi-platform sync clients.

---

## Architecture (Phase 1)

```text
  Desktop / Mobile / Obsidian CLI ─── /api/sync/*   ──┐
  Wear OS / Shortcuts / Voice     ─── /api/quick/*  ──┼──► Skryf Worker (TypeScript + Hono)
  AI Agents (Claude, Cursor, etc) ─── /mcp (MCP v2) ──┘       │
                                                              ├── R2 (`vault/<path>` plain `.md` + `.versions/<sha256>`)
                                                              ├── D1 (SQLite sync log, `[[wikilinks]]`, tags, `FTS5`)
                                                              ├── KV (`OAUTH_KV` for OAuth 2.1 clients, codes & tokens)
                                                              └── Async enrichment (`ctx.waitUntil` / optional Queue)
                                                                    └── Workers AI (`bge-base-en-v1.5`) + Vectorize
```

### Why This Design
- **100% Obsidian-portable:** Files in R2 live at `vault/<relative-path>` verbatim with zero proprietary metadata injected. Pull them anytime with `pnpm sync` or `rclone` and open them directly in Obsidian.
- **Fast, non-blocking saves:** `PUT /api/sync/file/*` writes to R2 + D1 (`FTS5` + graph) immediately and dispatches Workers AI embedding + Vectorize upsert asynchronously via `ctx.waitUntil()` (or an optional Cloudflare Queue). If AI/Vectorize is unconfigured or temporarily down, notes still save cleanly and search falls back to D1 `FTS5`.
- **Conflict-safe sync:** Optimistic concurrency via `X-Base-Sha256` with optional server-side 3-way Markdown line merging (`?merge=auto`). Overlapping edits return `409 Conflict` with conflict-marked Markdown instead of silently overwriting data.
- **Graph-safe Remote MCP:** Stateless `Streamable HTTP` MCP endpoint (`/mcp`) powered by `agents/mcp/server` (`createMcpHandler`) + `@modelcontextprotocol/server` v2. Tools are dynamically gated by OAuth/PAT scope so read-only agents never even see write/move/delete tools.
- **Standards-compliant OAuth 2.1:** Built with `@cloudflare/workers-oauth-provider` (`OAuthAuthorizationServer` + `OAuthResourceServer`), supporting RFC 9728 Protected Resource Metadata, RFC 8414 discovery, PKCE (`S256`), CIMD (MCP `2026-07-28`), Dynamic Client Registration (for older clients), and SHA-256 hashed D1 Personal Access Tokens (`skryf_pat_...`) for headless sync CLIs and Wear OS.

---

## Endpoints

### Public / Auth
| Route | Purpose |
| --- | --- |
| `GET /health` | Health check (no vault data or secrets) |
| `GET /.well-known/oauth-authorization-server` | RFC 8414 OAuth server metadata |
| `GET /.well-known/oauth-protected-resource/mcp` | RFC 9728 metadata for `/mcp` |
| `GET /.well-known/oauth-protected-resource/api` | RFC 9728 metadata for `/api` |
| `GET/POST /authorize` | CSRF-protected consent screen (`OWNER_SECRET` and/or GitHub OAuth) |
| `GET /oauth/github/callback` | GitHub OAuth callback (enforces `ALLOWED_GITHUB_USERS`) |
| `POST /oauth/token`, `/oauth/register`, `/oauth/revoke` | Token exchange, rotation, DCR, revocation |

### Sync Engine (`/api/sync/*`)
- `GET /api/sync/changes?since=<seq>&limit=500` (`vault:read`) — monotonic delta feed
- `GET /api/sync/tree?includeDeleted=false` (`vault:read`) — full manifest for bootstrap
- `GET /api/sync/file/<path>` (`vault:read`) — download raw file (`ETag` / `304`, `X-Skryf-Sha256`)
- `GET /api/sync/version/<sha256>` (`vault:read`) — fetch snapshot from `.versions/`
- `PUT /api/sync/file/<path>?merge=auto` (`vault:write`, or `vault:append` for new files in `Inbox/`) — upload with `X-Base-Sha256`
- `POST /api/sync/move` (`vault:write`) — atomic move/rename with vault-wide `[[wikilink]]` rewriting
- `DELETE /api/sync/file/<path>` (`vault:write`) — soft-delete (recoverable from `.versions/`)

### Quick Capture & Search
- `POST /api/quick/daily` (`vault:append`) — append note or `- [ ]` task to `Daily/YYYY-MM-DD.md`
- `POST /api/quick/inbox` (`vault:append`) — capture a new note into `Inbox/`
- `POST /api/quick/voice` (`vault:append`) — transcribe audio with Workers AI Whisper (`@cf/openai/whisper-large-v3-turbo`)
- `GET /api/search?q=...&mode=hybrid&folder=...&tag=...&expandGraph=true` (`vault:read`)

### Admin
- `GET /api/auth/tokens`, `POST /api/auth/tokens`, `DELETE /api/auth/tokens/:id` (`vault:admin`)
- `POST /api/admin/reindex?onlyPendingEmbeddings=false` (`vault:admin`)

### Remote MCP Server (`/mcp`)
| Tool | Minimum Scope | Description |
| --- | --- | --- |
| `search_notes` | `vault:read` | Hybrid `FTS5` + Vectorize RRF search with optional 1-hop graph context |
| `read_note` | `vault:read` | Read by path or `[[wikilink]]` name with frontmatter, outgoing links & backlinks |
| `list_notes` | `vault:read` | Filter by folder, tag, frontmatter key/value, or modified time |
| `explore_graph` | `vault:read` | 1–2 hop neighbors + unlinked mentions, orphan notes, or `Inbox/` queue |
| `recent_changes_and_undo` | `vault:read` (`vault:write` to undo) | Audit history with `actor` and 1-call snapshot rollback |
| `append_to_note` | `vault:append` | Append to Daily Note, `Inbox/`, or a specific `## Heading` |
| `write_note` | `vault:write` | Create/update with `expected_sha256` & 3-way auto-merge |
| `update_frontmatter` | `vault:write` | Patch YAML frontmatter without modifying body prose |
| `move_note` | `vault:write` | Move/rename and rewrite `[[wikilinks]]` across referencing notes |
| `delete_note` | `vault:write` | Soft-delete (recoverable from `.versions/`) |

---

## Deploying to Cloudflare (~5 Minutes)

### 1. Install Dependencies
```bash
pnpm install
```

### 2. Provision Core Resources
```bash
npx wrangler d1 create skryf-db
npx wrangler r2 bucket create skryf-vault
npx wrangler kv namespace create OAUTH_KV
```
Copy the returned `database_id` and KV `id` into `wrangler.jsonc`.

### 3. Apply D1 Schema Migrations
```bash
pnpm run db:migrate:remote
```

### 4. Configure Auth Secrets (Never Commit Secrets)
Generate strong random values:
```bash
npx wrangler secret put OWNER_SECRET       # e.g. openssl rand -base64 32
npx wrangler secret put CONSENT_SECRET     # 32+ chars for remembered consent cookies
```
Optionally enable **GitHub OAuth** on the `/authorize` consent screen (create a GitHub OAuth App with callback URL `https://<your-worker-url>/oauth/github/callback`):
```bash
npx wrangler secret put GITHUB_CLIENT_ID
npx wrangler secret put GITHUB_CLIENT_SECRET
npx wrangler secret put ALLOWED_GITHUB_USERS   # comma-separated GitHub logins, e.g. dubiza
```
Optionally pin `PUBLIC_URL` in `wrangler.jsonc` vars (e.g. `"https://skryf.yourdomain.com"`) if serving on a custom domain.

### 5. (Optional) Enable Async Semantic Search & Voice Transcription
```bash
npx wrangler vectorize create skryf-notes --dimensions=768 --metric=cosine
# Optional queue for high-volume bulk imports:
npx wrangler queues create skryf-embeddings
```
Uncomment the `ai`, `vectorize` (and optional `queues`) blocks in `wrangler.jsonc`.

### 6. Deploy
```bash
pnpm run deploy
```

---

## Connecting AI Agents via Remote MCP

Point any MCP client that supports Streamable HTTP + OAuth 2.1 to:
```text
https://<your-worker-url>/mcp
```
The client automatically discovers `/.well-known/oauth-protected-resource/mcp`, opens your `/authorize` consent screen in a browser, and lets you pick the exact scopes (`vault:read`, `vault:append`, `vault:write`, `offline_access`).

For headless agents or scripts, mint a scoped Personal Access Token (`skryf_pat_...`) via `POST /api/auth/tokens` (using an `vault:admin` OAuth session) and pass:
```text
Authorization: Bearer skryf_pat_...
```

---

## Syncing a Local Obsidian Vault Folder (`pnpm sync`)

Run two-way sync (with automatic 3-way Markdown merge and conflict-copy safety):
```bash
pnpm sync -- \
  --url https://<your-worker-url> \
  --token skryf_pat_... \
  --dir /path/to/your/obsidian-vault \
  --sync
```
Use `--push` or `--pull` for one-way transfers. Sync state lives locally in `.skryf-sync.json` inside your vault folder (already ignored by `.gitignore`).

---

## Local Development & Verification

```bash
cp .dev.vars.example .dev.vars   # fill in local test secrets
pnpm run db:migrate:local
pnpm run dev

pnpm run typecheck
pnpm test
npx wrangler deploy --dry-run
```

## License
MIT
