import { McpServer } from "@modelcontextprotocol/server";
import { createMcpHandler, getMcpAuthContext } from "agents/mcp/server";
import { z } from "zod";
import { appendToSectionOrEnd, updateFrontmatterContent } from "../markdown/links";
import { searchVault } from "../storage/search";
import {
  VaultConflictError,
  VaultNotFoundError,
  VaultPathError,
  VaultService,
  normalizeVaultPath,
} from "../storage/vault-service";
import type { AuthProps, Env } from "../types";
import { hasScope, isPathAllowed } from "../types";

function jsonContent(data: unknown) {
  return {
    content: [{ type: "text" as const, text: JSON.stringify(data, null, 2) }],
  };
}

function errorContent(message: string) {
  return {
    isError: true,
    content: [{ type: "text" as const, text: message }],
  };
}

export function handleMcpRequest(
  request: Request,
  env: Env,
  ctx: ExecutionContext,
  props: AuthProps,
  canonicalOrigin?: string,
): Promise<Response> {
  const createServer = () => {
    const authCtx = (getMcpAuthContext()?.props as AuthProps | undefined) ?? props;
    const scopes = authCtx.scopes ?? [];
    const allowedPrefix = authCtx.allowedPrefix ?? null;
    const actor = authCtx.actor.startsWith("mcp:") ? authCtx.actor : `mcp:${authCtx.actor}`;
    const vault = new VaultService(env);

    const server = new McpServer({
      name: "skryf",
      version: "0.1.0",
    });

    // ---------------- READ TOOLS (`vault:read`) ----------------
    if (hasScope(scopes, "vault:read")) {
      server.registerTool(
        "search_notes",
        {
          description:
            "Search the Obsidian-compatible Markdown vault using hybrid FTS5 keyword + Vectorize semantic search, with optional 1-hop knowledge graph expansion.",
          inputSchema: z.object({
            query: z.string().min(1).describe("Search text or natural-language question"),
            mode: z
              .enum(["hybrid", "keyword", "semantic"])
              .optional()
              .describe("Search mode (defaults to hybrid; auto-falls back to keyword if AI/Vectorize disabled)"),
            folder: z.string().optional().describe("Optional folder prefix filter, e.g. 'Projects'"),
            tag: z.string().optional().describe("Optional tag filter without leading #, e.g. 'project/active'"),
            limit: z.number().int().min(1).max(50).optional().describe("Max results (default 10)"),
            expand_graph: z
              .boolean()
              .optional()
              .describe("Include 1-hop outgoing links and incoming backlinks for each matched note"),
          }),
        },
        async ({ query, mode, folder, tag, limit, expand_graph }) => {
          const result = await searchVault(env, {
            query,
            mode,
            folder,
            tag,
            limit,
            expandGraph: expand_graph,
            allowedPrefix,
          });
          return jsonContent(result);
        },
      );

      server.registerTool(
        "read_note",
        {
          description:
            "Read a Markdown note by vault path or [[wikilink]] name, returning raw content, sha256, frontmatter, tags, tasks, outgoing links, and incoming backlinks.",
          inputSchema: z.object({
            path: z.string().min(1).describe("Note path (e.g. 'Projects/Alpha.md') or note name ('Alpha')"),
          }),
        },
        async ({ path }) => {
          const note = await vault.getNoteDetails(path);
          if (!note) return errorContent(`Note '${path}' not found.`);
          if (!isPathAllowed(note.path, allowedPrefix)) {
            return errorContent(`Access denied for '${note.path}'.`);
          }
          return jsonContent(note);
        },
      );

      server.registerTool(
        "list_notes",
        {
          description:
            "List Markdown notes filtered by folder, tag, YAML frontmatter property, or modification timestamp.",
          inputSchema: z.object({
            folder: z.string().optional().describe("Optional folder prefix filter"),
            tag: z.string().optional().describe("Optional tag filter (supports nested tags)"),
            frontmatter_key: z.string().optional().describe("YAML frontmatter key to require"),
            frontmatter_value: z.string().optional().describe("Expected frontmatter value (case-insensitive)"),
            updated_since: z.number().optional().describe("Filter notes modified at or after this Unix ms timestamp"),
            limit: z.number().int().min(1).max(200).optional(),
            offset: z.number().int().min(0).optional(),
          }),
        },
        async (args) => {
          const notes = await vault.listNotes({
            folder: args.folder,
            tag: args.tag,
            frontmatterKey: args.frontmatter_key,
            frontmatterValue: args.frontmatter_value,
            updatedSinceMs: args.updated_since,
            limit: args.limit,
            offset: args.offset,
            allowedPrefix,
          });
          return jsonContent({ count: notes.length, notes });
        },
      );

      server.registerTool(
        "explore_graph",
        {
          description:
            "Explore the knowledge graph: 1–2 hop neighbors & unlinked mentions for a note, orphan notes with zero links, or notes in Inbox/ awaiting triage.",
          inputSchema: z.object({
            mode: z.enum(["neighbors", "orphans", "inbox"]),
            path: z.string().optional().describe("Required when mode='neighbors'"),
            depth: z.number().int().min(1).max(2).optional().describe("Hop depth (1 or 2, default 1)"),
            inbox_folder: z.string().optional().describe("Override Inbox folder name (default 'Inbox')"),
          }),
        },
        async ({ mode, path, depth, inbox_folder }) => {
          try {
            if (mode === "neighbors" && path) {
              const resolved = await vault.resolveNotePath(path);
              if (resolved && !isPathAllowed(resolved, allowedPrefix)) {
                return errorContent(`Access denied for '${resolved}'.`);
              }
            }
            const graph = await vault.exploreGraph({
              mode,
              path,
              depth,
              inboxFolder: inbox_folder,
              allowedPrefix,
            });
            return jsonContent(graph);
          } catch (error) {
            if (error instanceof VaultNotFoundError || error instanceof VaultPathError) {
              return errorContent(error.message);
            }
            throw error;
          }
        },
      );
    }

    // ---------------- APPEND TOOL (`vault:append`) ----------------
    if (hasScope(scopes, "vault:append")) {
      server.registerTool(
        "append_to_note",
        {
          description:
            "Append Markdown text or tasks to today's Daily Note, a new Inbox note, or a specific note (optionally under a ## Heading) without rewriting the whole file.",
          inputSchema: z.object({
            text: z.string().min(1).describe("Markdown text to append"),
            path: z.string().optional().describe("Target note path (omit if daily=true)"),
            daily: z.boolean().optional().describe("If true, appends to Daily/YYYY-MM-DD.md"),
            heading: z.string().optional().describe("Optional Markdown heading section to append under"),
            as_task: z.boolean().optional().describe("Format text as a '- [ ] ' task item"),
          }),
        },
        async ({ text, path, daily, heading, as_task }) => {
          try {
            const today = new Date().toISOString().slice(0, 10);
            const targetPath = daily
              ? `Daily/${today}.md`
              : path
                ? normalizeVaultPath(path)
                : `Inbox/Note ${new Date().toISOString().replace(/[:.]/g, "-").slice(0, 19)}.md`;

            if (!isPathAllowed(targetPath, allowedPrefix)) {
              return errorContent(`Access denied for '${targetPath}'.`);
            }

            const entry = as_task ? `- [ ] ${text.trim()}` : text.trim();
            const existing = await vault.getFile(targetPath);
            if (existing && !hasScope(scopes, "vault:write") && !daily && !targetPath.startsWith("Inbox/")) {
              return errorContent("Appending to existing notes outside Daily/ or Inbox/ requires vault:write scope.");
            }

            const nextContent = existing
              ? appendToSectionOrEnd(await existing.object.text(), entry, heading)
              : daily
                ? appendToSectionOrEnd(
                    `---\ndate: ${today}\ntags:\n  - daily\n---\n\n# ${today}\n`,
                    entry,
                    heading,
                  )
                : appendToSectionOrEnd("", entry, heading);

            const saved = await vault.putFile({
              path: targetPath,
              body: nextContent,
              expectedBaseSha256: existing?.record.sha256 ?? null,
              autoMerge: true,
              actor,
              ctx,
            });
            return jsonContent(saved);
          } catch (error) {
            if (error instanceof VaultPathError || error instanceof VaultConflictError) {
              return errorContent(error.message);
            }
            throw error;
          }
        },
      );
    }

    // ---------------- WRITE / ORGANIZE TOOLS (`vault:write`) ----------------
    if (hasScope(scopes, "vault:write")) {
      server.registerTool(
        "write_note",
        {
          description:
            "Create or update a Markdown note. Supports expected_sha256 optimistic concurrency and automatic 3-way Markdown merge.",
          inputSchema: z.object({
            path: z.string().min(1).describe("Vault-relative path, e.g. 'Projects/Roadmap.md'"),
            content: z.string().describe("Full Markdown content"),
            expected_sha256: z.string().optional().describe("Base SHA-256 for conflict protection"),
            auto_merge: z.boolean().optional().describe("Attempt 3-way line merge if remote changed"),
          }),
        },
        async ({ path, content, expected_sha256, auto_merge }) => {
          try {
            const normalized = normalizeVaultPath(path);
            if (!isPathAllowed(normalized, allowedPrefix)) {
              return errorContent(`Access denied for '${normalized}'.`);
            }
            const saved = await vault.putFile({
              path: normalized,
              body: content,
              expectedBaseSha256: expected_sha256 ?? null,
              autoMerge: auto_merge ?? true,
              actor,
              ctx,
            });
            return jsonContent(saved);
          } catch (error) {
            if (error instanceof VaultConflictError || error instanceof VaultPathError) {
              return errorContent(error.message);
            }
            throw error;
          }
        },
      );

      server.registerTool(
        "update_frontmatter",
        {
          description:
            "Safely patch YAML frontmatter properties (pass null to delete a key) without altering the note body.",
          inputSchema: z.object({
            path: z.string().min(1),
            properties: z.record(z.string(), z.unknown()).describe("Frontmatter keys to set or delete (null removes)"),
          }),
        },
        async ({ path, properties }) => {
          const note = await vault.getNoteDetails(path);
          if (!note) return errorContent(`Note '${path}' not found.`);
          if (!isPathAllowed(note.path, allowedPrefix)) {
            return errorContent(`Access denied for '${note.path}'.`);
          }
          const updated = updateFrontmatterContent(note.content, properties);
          const saved = await vault.putFile({
            path: note.path,
            body: updated,
            expectedBaseSha256: note.sha256,
            actor,
            ctx,
          });
          return jsonContent({ ...saved, frontmatter: properties });
        },
      );

      server.registerTool(
        "move_note",
        {
          description:
            "Move or rename a note and automatically rewrite [[wikilinks]] across all referencing notes in the vault.",
          inputSchema: z.object({
            from_path: z.string().min(1),
            to_path: z.string().min(1),
            rewrite_links: z.boolean().optional().describe("Rewrite vault-wide [[wikilinks]] (default true)"),
          }),
        },
        async ({ from_path, to_path, rewrite_links }) => {
          try {
            const fromNorm = normalizeVaultPath(from_path);
            const toNorm = normalizeVaultPath(to_path);
            if (!isPathAllowed(fromNorm, allowedPrefix) || !isPathAllowed(toNorm, allowedPrefix)) {
              return errorContent("Access denied for source or destination path prefix.");
            }
            const moved = await vault.moveFile({
              fromPath: fromNorm,
              toPath: toNorm,
              rewriteLinks: rewrite_links ?? true,
              actor,
              ctx,
            });
            return jsonContent(moved);
          } catch (error) {
            if (
              error instanceof VaultNotFoundError ||
              error instanceof VaultConflictError ||
              error instanceof VaultPathError
            ) {
              return errorContent(error.message);
            }
            throw error;
          }
        },
      );

      server.registerTool(
        "delete_note",
        {
          description: "Soft-delete a note (the previous content remains recoverable in .versions/ via undo).",
          inputSchema: z.object({
            path: z.string().min(1),
          }),
        },
        async ({ path }) => {
          try {
            const normalized = normalizeVaultPath(path);
            if (!isPathAllowed(normalized, allowedPrefix)) {
              return errorContent(`Access denied for '${normalized}'.`);
            }
            const deleted = await vault.deleteFile({ path: normalized, actor, ctx });
            return jsonContent({ deleted: true, ...deleted });
          } catch (error) {
            if (error instanceof VaultNotFoundError || error instanceof VaultPathError) {
              return errorContent(error.message);
            }
            throw error;
          }
        },
      );
    }

    // ---------------- AUDIT / UNDO TOOL ----------------
    if (hasScope(scopes, "vault:read")) {
      const canUndo = hasScope(scopes, "vault:write");
      server.registerTool(
        "recent_changes_and_undo",
        {
          description: canUndo
            ? "List recent vault revisions (showing actor and seq) or revert a specific revision seq using its .versions/ snapshot."
            : "List recent vault revisions (read-only token cannot undo changes).",
          inputSchema: z.object({
            limit: z.number().int().min(1).max(100).optional(),
            path: z.string().optional().describe("Optional filter by note path"),
            undo_seq: z.number().int().positive().optional().describe("If provided (requires vault:write), reverts this seq"),
          }),
        },
        async ({ limit, path, undo_seq }) => {
          try {
            if (undo_seq !== undefined) {
              if (!canUndo) {
                return errorContent("Undoing changes requires vault:write scope.");
              }
              const reverted = await vault.undoChange({ seq: undo_seq, actor, ctx });
              return jsonContent(reverted);
            }
            const changes = await vault.getRecentChanges(limit ?? 25, path);
            const visible = allowedPrefix
              ? changes.filter(
                  (ch) =>
                    isPathAllowed(ch.path, allowedPrefix) ||
                    (ch.old_path ? isPathAllowed(ch.old_path, allowedPrefix) : false),
                )
              : changes;
            return jsonContent({ changes: visible });
          } catch (error) {
            if (error instanceof VaultNotFoundError || error instanceof VaultPathError) {
              return errorContent(error.message);
            }
            throw error;
          }
        },
      );
    }

    return server;
  };

  const allowedHostnames = canonicalOrigin ? [new URL(canonicalOrigin).hostname] : undefined;
  const handler = createMcpHandler(createServer, {
    route: "/mcp",
    ...(allowedHostnames ? { allowedHostnames } : {}),
    authContext: { props: props as unknown as Record<string, unknown> },
  });
  return handler(request, env, ctx);
}
