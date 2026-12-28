# Skryf

**Skryf** (Afrikaans for *"write"*) is a Cloudflare-native, Obsidian-compatible Markdown vault sync engine, personal knowledge graph, Remote MCP server, and native Kotlin foldable-first Android client managed in a **Turborepo + pnpm** monorepo.

It keeps your notes as **plain, unmodified Markdown files** inside Cloudflare R2 (`vault/<path>`) and local POSIX storage, mirrors metadata, `[[wikilinks]]`, `#tags`, and full-text search into SQLite `FTS5` (D1 on the edge, bundled SQLite on Android), enriches semantic search **asynchronously** via Workers AI + Vectorize, and secures access with **OAuth 2.1 (`@cloudflare/workers-oauth-provider`)** and SHA-256 hashed Personal Access Tokens (`skryf_pat_...`).

---

## Monorepo Layout (Turborepo + pnpm)

```text
skryf/
├── package.json                        # Root Turborepo scripts (build, test, typecheck, lint, dev, sync)
├── pnpm-workspace.yaml                 # apps/* + packages/*
├── turbo.json                          # Task graph + strict-env pass-through for JDK / Android SDK / Cloudflare
├── .github/workflows/ci.yml            # ubuntu-24.04 CI (TypeScript/Worker + Gradle Android)
├── packages/
│   ├── tsconfig/                       # @skryf/tsconfig — shared TS configs
│   └── core/                           # @skryf/core — Obsidian Markdown parser, wikilink resolver/rewriter,
│                                       #   3-way line merge, FTS5 sanitizer + golden fixtures/*.json
└── apps/
    ├── worker/                         # @skryf/worker — Cloudflare Worker (Hono, R2, D1, OAuth 2.1, MCP)
    ├── sync-cli/                       # @skryf/sync-cli — Headless local Obsidian folder sync CLI
    └── android/                        # @skryf/android — Thin package.json + Gradle multi-module Android app
        ├── core-model/                 # Pure Kotlin DTOs, scopes, path validation, domain models
        ├── core-markdown/              # Pure Kotlin port tested against packages/core/fixtures/markdown-suite.json
        ├── core-network/               # OkHttp client, OAuth 2.1 PKCE + DCR + token refresh, PAT auth
        ├── core-storage/               # PosixVaultFileSystem, optional SAF Obsidian mirror, BundledSQLiteDriver FTS5,
        │                               #   Android Keystore credential store, DeltaSyncEngine, WorkManager sync
        ├── feature-editor/             # Compose Live Preview editor (IME-safe OffsetMapping), Properties, Reading mode
        └── app/                        # Foldable-first Material 3 app (Compact, Book dual-pane/split, Tabletop deck)
```

---

## Phase 2 Highlights — Native Kotlin Foldable Android Client

- **Foldable-First Adaptive Postures (`androidx.window` + Material 3 Adaptive)**:
  - **Folded / Phone (`NormalCompact`)**: Single-pane Vault/Daily/Search/Tasks navigation + bottom-sheet Knowledge Inspector + Predictive Back.
  - **Unfolded Book Posture (`BookPosture`)**: `NavigationRail` + hinge-aligned dual-pane workspace avoiding the physical crease across 3 modes: *List + Editor*, *Editor + Knowledge Inspector* (Backlinks, Unlinked Mentions with 1-tap Link, Local Graph Canvas, Outline), and *Split-Note Dual Editor* across the fold.
  - **Half-Opened Flex / Tabletop (`TabletopPosture`)**: Upper screen displays clean Reading view above the crease; lower screen presents a tactile *Tabletop Capture Deck* with Voice Memo recording (`POST /api/quick/voice` or offline Inbox fallback), quick Daily task/note input, and 1-tap task toggles.
  - **Fold ↔ Unfold Continuity**: Active drafts, cursor positions, and split-pane targets persist in `SavedStateHandle` across posture transitions.
- **Native Compose Live Preview Editor (`:feature-editor`)**:
  - Three modes: **Live Preview**, **Source**, and **Reading**.
  - Cursor-line and Gboard IME composition guard enforces 1:1 offset mapping on the active line and while composing, while collapsing Markdown delimiters (`#`, `**`, `*`, `~~`, `==`, `` ` ``, `[[target|alias]]`, `- [ ]` / `- [x]`) on inactive lines.
  - Includes collapsible YAML Properties header, inline `[[wikilink]]` and `#tag` autocomplete, interactive Reading mode callouts/tasks/code copy, IME toolbar, and hardware keyboard shortcuts (`Ctrl+B`, `Ctrl+I`, `Ctrl+K`, `Ctrl+E`, `Ctrl+Enter`).
- **Offline SQLite FTS5 + Dual Local Storage (`:core-storage`)**:
  - Uses `BundledSQLiteDriver` (`androidx.sqlite:sqlite-bundled`) so `FTS5` (`porter unicode61`, `bm25()`, `snippet()`) behaves consistently across every Android OEM and JVM unit tests.
  - Stores plain `.md` files in fast app-managed POSIX storage (`filesDir/vaults/default`) with atomic writes and a `.skryf/versions/<sha256>` base snapshot cache.
  - Optional **SAF Shared Folder Mirror** links an on-device Obsidian Mobile vault folder for two-way incremental sync with 3-way merge safety.
- **Dual Auth & Conflict-Safe Delta Sync**:
  - Supports **1-click OAuth 2.1 PKCE** via Chrome Custom Tabs (targeting the `/api` audience via `/oauth/mobile-callback` trampoline) and **Personal Access Tokens (`skryf_pat_...`)**, encrypted at rest with AES-256-GCM in `AndroidKeyStore`.
  - Bootstraps via `GET /api/sync/tree` (6 concurrent downloads), coalesces `/api/sync/changes`, merges offline edits with `threeWayMergeMarkdown`, queues explicit `move` operations with local backlink rewriting, and preserves overlapping conflicts as non-destructive conflict copies.

---

## Architecture (Cloudflare Worker — Phase 1 + Phase 2 Fixes)

```text
  Android / Desktop / Sync CLI  ─── /api/sync/*   ──┐
  Wear OS (Phase 3) / Voice     ─── /api/quick/*  ──┼──► Skryf Worker (apps/worker)
  AI Agents (Claude, Cursor...) ─── /mcp (MCP v2) ──┘       │
                                                            ├── R2 (`vault/<path>` plain `.md` + `.versions/<sha256>`)
                                                            ├── D1 (`files`, `changes`, `notes_meta`, `note_links`, `FTS5`)
                                                            ├── KV (`OAUTH_KV` for OAuth 2.1 clients, codes & tokens)
                                                            └── Async enrichment (`ctx.waitUntil` / optional Queue)
                                                                  └── Workers AI (`bge-base-en-v1.5`) + Vectorize
```

### Worker Endpoints
- **Auth & Discovery**: `GET /health`, `GET /.well-known/oauth-authorization-server`, `GET /.well-known/oauth-protected-resource/{mcp,api}`, `GET/POST /authorize`, `GET /oauth/github/callback`, `GET /oauth/mobile-callback` (hardcoded to `com.dubiza.skryf://oauth2redirect`), `POST /oauth/{token,register,revoke}`
- **Sync (`/api/sync/*`)**: `GET /changes`, `GET /tree`, `GET /file/<path>`, `GET /version/<sha256>`, `PUT /file/<path>?merge=auto`, `POST /move`, `DELETE /file/<path>`
- **Quick Capture & Search**: `POST /api/quick/{daily,inbox,voice}`, `GET /api/search`
- **Admin**: `GET/POST/DELETE /api/auth/tokens`, `POST /api/admin/reindex`
- **Remote MCP (`/mcp`)**: 10 scope-gated tools (`search_notes`, `read_note`, `list_notes`, `explore_graph`, `recent_changes_and_undo`, `append_to_note`, `write_note`, `update_frontmatter`, `move_note`, `delete_note`)

*(Phase 2 also tightened `isPathAllowed` and SQL search filtering to enforce strict folder boundaries and added CORS `OPTIONS` preflight support exposing Skryf sync headers.)*

---

## Development & Verification

### Install & Run via Turborepo
```bash
pnpm install
pnpm turbo run typecheck test build
```

### TypeScript / Cloudflare Worker Only
```bash
pnpm turbo run typecheck test build --filter=!@skryf/android
pnpm run dev              # starts wrangler dev for @skryf/worker
pnpm run db:migrate:local
pnpm run deploy:worker
```

### Sync a Local Obsidian Vault Folder (`@skryf/sync-cli`)
```bash
pnpm run sync -- \
  --url https://<your-worker-url> \
  --token skryf_pat_... \
  --dir /path/to/your/obsidian-vault \
  --sync
```

### Android App (`apps/android`)
Open `apps/android` directly in Android Studio, or build from the CLI (JDK 21 + Android SDK 35 required):
```bash
cd apps/android
gradle test lintDebug assembleDebug --build-cache
```

### Deploying the Cloudflare Worker
```bash
cd apps/worker
npx wrangler d1 create skryf-db
npx wrangler r2 bucket create skryf-vault
npx wrangler kv namespace create OAUTH_KV
# Update IDs in apps/worker/wrangler.jsonc
pnpm run db:migrate:remote
npx wrangler secret put OWNER_SECRET
npx wrangler secret put CONSENT_SECRET
pnpm run deploy:worker
```

## License
MIT
