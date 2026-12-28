import { Hono } from "hono";
import { insufficientScope, type OAuthResourceAuth } from "@cloudflare/workers-oauth-provider";
import {
  VaultConflictError,
  VaultNotFoundError,
  VaultPathError,
  VaultService,
  normalizeVaultPath,
} from "../storage/vault-service";
import type { AuthProps, Env } from "../types";
import { hasScope, isPathAllowed } from "../types";

export interface ApiHonoEnv {
  Bindings: Env;
  Variables: {
    authProps: AuthProps;
    oauthAuth: OAuthResourceAuth;
    execCtx: ExecutionContext;
  };
}

function extractWildcardPath(requestUrl: string, prefix: string): string {
  const url = new URL(requestUrl);
  if (!url.pathname.startsWith(prefix)) return "";
  return url.pathname.slice(prefix.length);
}

export function createSyncRouter(): Hono<ApiHonoEnv> {
  const app = new Hono<ApiHonoEnv>();

  app.get("/changes", async (c) => {
    const auth = c.get("oauthAuth");
    const props = c.get("authProps");
    if (!hasScope(auth.scope, "vault:read")) {
      return insufficientScope(auth, ["vault:read"]);
    }

    const since = Number.parseInt(c.req.query("since") ?? "0", 10);
    const limit = Number.parseInt(c.req.query("limit") ?? "500", 10);
    const vault = new VaultService(c.env);
    const result = await vault.getChanges(Number.isFinite(since) ? since : 0, Number.isFinite(limit) ? limit : 500);

    const changes = props.allowedPrefix
      ? result.changes.filter(
          (ch) =>
            isPathAllowed(ch.path, props.allowedPrefix) ||
            (ch.old_path ? isPathAllowed(ch.old_path, props.allowedPrefix) : false),
        )
      : result.changes;

    return c.json({
      cursor: result.cursor,
      hasMore: result.hasMore,
      changes,
    });
  });

  app.get("/tree", async (c) => {
    const auth = c.get("oauthAuth");
    const props = c.get("authProps");
    if (!hasScope(auth.scope, "vault:read")) {
      return insufficientScope(auth, ["vault:read"]);
    }

    const includeDeleted = c.req.query("includeDeleted") === "true";
    const vault = new VaultService(c.env);
    const tree = await vault.getTree(includeDeleted);
    const files = props.allowedPrefix
      ? tree.files.filter((f) => isPathAllowed(f.path, props.allowedPrefix))
      : tree.files;
    return c.json({ latestSeq: tree.latestSeq, files });
  });

  app.get("/version/:sha256", async (c) => {
    const auth = c.get("oauthAuth");
    if (!hasScope(auth.scope, "vault:read")) {
      return insufficientScope(auth, ["vault:read"]);
    }

    try {
      const vault = new VaultService(c.env);
      const obj = await vault.getVersion(c.req.param("sha256"));
      if (!obj) return c.json({ error: "Version snapshot not found" }, 404);
      const headers = new Headers();
      headers.set("Content-Type", obj.httpMetadata?.contentType ?? "application/octet-stream");
      headers.set("Cache-Control", "private, max-age=31536000, immutable");
      return new Response(obj.body, { status: 200, headers });
    } catch (error) {
      if (error instanceof VaultPathError) {
        return c.json({ error: error.message }, 400);
      }
      throw error;
    }
  });

  app.get("/file/*", async (c) => {
    const auth = c.get("oauthAuth");
    const props = c.get("authProps");
    if (!hasScope(auth.scope, "vault:read")) {
      return insufficientScope(auth, ["vault:read"]);
    }

    try {
      const rawPath = extractWildcardPath(c.req.url, "/api/sync/file/");
      const normalized = normalizeVaultPath(rawPath);
      if (!isPathAllowed(normalized, props.allowedPrefix)) {
        return c.json({ error: "Access denied for this path prefix" }, 403);
      }

      const vault = new VaultService(c.env);
      const file = await vault.getFile(normalized);
      if (!file) return c.json({ error: "File not found" }, 404);

      const etag = `"${file.record.sha256}"`;
      if (c.req.header("If-None-Match") === etag) {
        return new Response(null, { status: 304, headers: { ETag: etag } });
      }

      const headers = new Headers();
      headers.set("Content-Type", file.record.mime_type);
      headers.set("ETag", etag);
      headers.set("X-Skryf-Sha256", file.record.sha256);
      headers.set("X-Skryf-Mtime-Ms", String(file.record.mtime_ms));
      headers.set("X-Skryf-Seq", String(file.record.last_seq));
      return new Response(file.object.body, { status: 200, headers });
    } catch (error) {
      if (error instanceof VaultPathError) return c.json({ error: error.message }, 400);
      throw error;
    }
  });

  app.put("/file/*", async (c) => {
    const auth = c.get("oauthAuth");
    const props = c.get("authProps");

    let normalized: string;
    try {
      normalized = normalizeVaultPath(extractWildcardPath(c.req.url, "/api/sync/file/"));
    } catch (error) {
      return c.json({ error: error instanceof Error ? error.message : "Invalid path" }, 400);
    }

    if (!isPathAllowed(normalized, props.allowedPrefix)) {
      return c.json({ error: "Access denied for this path prefix" }, 403);
    }

    const canWrite = hasScope(auth.scope, "vault:write");
    const canAppendInbox =
      hasScope(auth.scope, "vault:append") &&
      (normalized.startsWith("Inbox/") || Boolean(props.allowedPrefix));

    if (!canWrite && !canAppendInbox) {
      return insufficientScope(auth, ["vault:write"], "Requires vault:write scope");
    }

    const vault = new VaultService(c.env);
    if (!canWrite) {
      // Append-scoped tokens may only create new files inside Inbox/ or allowedPrefix
      const existing = await vault.getFile(normalized);
      if (existing) {
        return insufficientScope(auth, ["vault:write"], "Overwriting existing notes requires vault:write");
      }
    }

    const body = new Uint8Array(await c.req.arrayBuffer());
    const expectedBaseSha256 = c.req.header("X-Base-Sha256") ?? null;
    const mtimeHeader = c.req.header("X-Mtime-Ms");
    const mtimeMs = mtimeHeader ? Number.parseInt(mtimeHeader, 10) : undefined;
    const autoMerge = c.req.query("merge") === "auto";

    try {
      const saved = await vault.putFile({
        path: normalized,
        body,
        mimeType: c.req.header("Content-Type"),
        mtimeMs: mtimeMs && Number.isFinite(mtimeMs) ? mtimeMs : undefined,
        expectedBaseSha256,
        autoMerge,
        actor: props.actor,
        ctx: c.get("execCtx"),
      });
      return c.json(saved, saved.unchanged ? 200 : 200);
    } catch (error) {
      if (error instanceof VaultConflictError) {
        return c.json(
          {
            error: error.message,
            currentSha256: error.currentSha256,
            currentMtimeMs: error.currentMtimeMs,
            hasBaseVersion: error.hasBaseVersion,
            conflictMarkdown: error.conflictMarkdown,
          },
          409,
        );
      }
      if (error instanceof VaultPathError) return c.json({ error: error.message }, 400);
      throw error;
    }
  });

  app.post("/move", async (c) => {
    const auth = c.get("oauthAuth");
    const props = c.get("authProps");
    if (!hasScope(auth.scope, "vault:write")) {
      return insufficientScope(auth, ["vault:write"]);
    }

    const payload = (await c.req.json().catch(() => null)) as {
      fromPath?: string;
      toPath?: string;
      rewriteLinks?: boolean;
    } | null;
    if (!payload?.fromPath || !payload?.toPath) {
      return c.json({ error: "Both fromPath and toPath are required" }, 400);
    }

    try {
      const fromNorm = normalizeVaultPath(payload.fromPath);
      const toNorm = normalizeVaultPath(payload.toPath);
      if (
        !isPathAllowed(fromNorm, props.allowedPrefix) ||
        !isPathAllowed(toNorm, props.allowedPrefix)
      ) {
        return c.json({ error: "Access denied for this path prefix" }, 403);
      }

      const vault = new VaultService(c.env);
      const moved = await vault.moveFile({
        fromPath: fromNorm,
        toPath: toNorm,
        rewriteLinks: payload.rewriteLinks ?? true,
        actor: props.actor,
        ctx: c.get("execCtx"),
      });
      return c.json(moved);
    } catch (error) {
      if (error instanceof VaultNotFoundError) return c.json({ error: error.message }, 404);
      if (error instanceof VaultConflictError) return c.json({ error: error.message }, 409);
      if (error instanceof VaultPathError) return c.json({ error: error.message }, 400);
      throw error;
    }
  });

  app.delete("/file/*", async (c) => {
    const auth = c.get("oauthAuth");
    const props = c.get("authProps");
    if (!hasScope(auth.scope, "vault:write")) {
      return insufficientScope(auth, ["vault:write"]);
    }

    try {
      const normalized = normalizeVaultPath(extractWildcardPath(c.req.url, "/api/sync/file/"));
      if (!isPathAllowed(normalized, props.allowedPrefix)) {
        return c.json({ error: "Access denied for this path prefix" }, 403);
      }

      const vault = new VaultService(c.env);
      const deleted = await vault.deleteFile({
        path: normalized,
        expectedBaseSha256: c.req.header("X-Base-Sha256") ?? null,
        actor: props.actor,
        ctx: c.get("execCtx"),
      });
      return c.json({ path: deleted.path, deleted: true, seq: deleted.seq });
    } catch (error) {
      if (error instanceof VaultNotFoundError) return c.json({ error: error.message }, 404);
      if (error instanceof VaultConflictError) return c.json({ error: error.message }, 409);
      if (error instanceof VaultPathError) return c.json({ error: error.message }, 400);
      throw error;
    }
  });

  return app;
}
