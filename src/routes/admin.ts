import { Hono } from "hono";
import { insufficientScope } from "@cloudflare/workers-oauth-provider";
import {
  createPersonalAccessToken,
  listPersonalAccessTokens,
  revokePersonalAccessToken,
} from "../auth/pat";
import { searchVault, type SearchMode } from "../storage/search";
import { VaultService } from "../storage/vault-service";
import { hasScope } from "../types";
import type { ApiHonoEnv } from "./sync";

export function createAdminAndSearchRouter(): Hono<ApiHonoEnv> {
  const app = new Hono<ApiHonoEnv>();

  app.get("/search", async (c) => {
    const auth = c.get("oauthAuth");
    const props = c.get("authProps");
    if (!hasScope(auth.scope, "vault:read")) {
      return insufficientScope(auth, ["vault:read"]);
    }

    const query = c.req.query("q") ?? "";
    if (!query.trim()) {
      return c.json({ error: "Query parameter 'q' is required" }, 400);
    }

    const modeRaw = c.req.query("mode") ?? "hybrid";
    const mode: SearchMode =
      modeRaw === "keyword" || modeRaw === "semantic" ? modeRaw : "hybrid";
    const limit = Number.parseInt(c.req.query("limit") ?? "10", 10);

    const results = await searchVault(c.env, {
      query,
      mode,
      folder: c.req.query("folder") || undefined,
      tag: c.req.query("tag") || undefined,
      limit: Number.isFinite(limit) ? limit : 10,
      expandGraph: c.req.query("expandGraph") === "true",
      allowedPrefix: props.allowedPrefix,
    });
    return c.json(results);
  });

  app.get("/auth/tokens", async (c) => {
    const auth = c.get("oauthAuth");
    if (!hasScope(auth.scope, "vault:admin")) {
      return insufficientScope(auth, ["vault:admin"]);
    }
    const tokens = await listPersonalAccessTokens(c.env.DB);
    return c.json({ tokens });
  });

  app.post("/auth/tokens", async (c) => {
    const auth = c.get("oauthAuth");
    if (!hasScope(auth.scope, "vault:admin")) {
      return insufficientScope(auth, ["vault:admin"]);
    }

    const payload = (await c.req.json().catch(() => null)) as {
      name?: string;
      scopes?: string[];
      allowedPrefix?: string | null;
      expiresInDays?: number | null;
    } | null;

    if (!payload?.name?.trim()) {
      return c.json({ error: "'name' is required" }, 400);
    }
    if (!Array.isArray(payload.scopes) || payload.scopes.length === 0) {
      return c.json({ error: "'scopes' must be a non-empty array" }, 400);
    }

    try {
      const created = await createPersonalAccessToken(c.env.DB, {
        name: payload.name,
        scopes: payload.scopes,
        allowedPrefix: payload.allowedPrefix ?? null,
        expiresInDays: payload.expiresInDays ?? null,
      });
      return c.json(created, 201);
    } catch (error) {
      return c.json({ error: error instanceof Error ? error.message : "Invalid token request" }, 400);
    }
  });

  app.delete("/auth/tokens/:id", async (c) => {
    const auth = c.get("oauthAuth");
    if (!hasScope(auth.scope, "vault:admin")) {
      return insufficientScope(auth, ["vault:admin"]);
    }
    const revoked = await revokePersonalAccessToken(c.env.DB, c.req.param("id"));
    if (!revoked) return c.json({ error: "Token not found or already revoked" }, 404);
    return c.json({ revoked: true, id: c.req.param("id") });
  });

  app.post("/admin/reindex", async (c) => {
    const auth = c.get("oauthAuth");
    if (!hasScope(auth.scope, "vault:admin")) {
      return insufficientScope(auth, ["vault:admin"]);
    }
    const onlyPending = c.req.query("onlyPendingEmbeddings") === "true";
    const vault = new VaultService(c.env);
    const result = await vault.reindexAll({
      onlyPendingEmbeddings: onlyPending,
      ctx: c.get("execCtx"),
    });
    return c.json(result);
  });

  return app;
}
