import { Hono } from "hono";
import {
  handleAuthorizeGet,
  handleAuthorizePost,
  handleGitHubCallback,
} from "./auth/authorize-routes";
import { getOAuthWiring, resolveCanonicalOrigin } from "./auth/oauth";
import { handleMcpRequest } from "./mcp/server";
import { createAdminAndSearchRouter } from "./routes/admin";
import { createQuickRouter } from "./routes/quick";
import { createSyncRouter, type ApiHonoEnv } from "./routes/sync";
import { processEmbeddingJob } from "./storage/embeddings";
import type { EmbeddingJobMessage, Env } from "./types";

const apiApp = new Hono<ApiHonoEnv>();
apiApp.route("/api/sync", createSyncRouter());
apiApp.route("/api/quick", createQuickRouter());
apiApp.route("/api", createAdminAndSearchRouter());

const protectedHandlers = {
  onMcp(
    request: Request,
    env: Env,
    ctx: ExecutionContext<import("./types").AuthProps> & {
      readonly auth: import("@cloudflare/workers-oauth-provider").OAuthResourceAuth;
    },
  ) {
    return handleMcpRequest(
      request,
      env,
      ctx,
      {
        ...ctx.props,
        scopes: ctx.auth.scope,
      },
      ctx.auth.audience ? new URL(ctx.auth.audience).origin : undefined,
    );
  },
  onApi(
    request: Request,
    env: Env,
    ctx: ExecutionContext<import("./types").AuthProps> & {
      readonly auth: import("@cloudflare/workers-oauth-provider").OAuthResourceAuth;
    },
  ) {
    const subApp = new Hono<ApiHonoEnv>();
    subApp.use("*", async (c, next) => {
      c.set("authProps", { ...ctx.props, scopes: ctx.auth.scope });
      c.set("oauthAuth", ctx.auth);
      c.set("execCtx", ctx);
      await next();
    });
    subApp.route("/", apiApp);
    return subApp.fetch(request, env, ctx);
  },
};

export default {
  async fetch(request: Request, env: Env, ctx: ExecutionContext): Promise<Response> {
    const url = new URL(request.url);

    // Public health check (contains zero secrets or vault data)
    if (url.pathname === "/health" && request.method === "GET") {
      return Response.json({ ok: true, service: "skryf", version: "0.1.0" });
    }

    const originResult = resolveCanonicalOrigin(request, env);
    if (!originResult.ok) {
      return new Response(originResult.message, { status: originResult.status });
    }
    const { origin } = originResult;
    const oauth = getOAuthWiring(origin, protectedHandlers);

    // RFC 9728 Protected Resource Metadata + protected /mcp endpoint
    if (
      url.pathname === "/mcp" ||
      url.pathname.startsWith("/mcp/") ||
      url.pathname === "/.well-known/oauth-protected-resource/mcp"
    ) {
      return oauth.mcpResource.fetch(request, env, ctx);
    }

    // RFC 9728 Protected Resource Metadata + protected /api endpoint
    if (
      url.pathname === "/api" ||
      url.pathname.startsWith("/api/") ||
      url.pathname === "/.well-known/oauth-protected-resource/api"
    ) {
      return oauth.apiResource.fetch(request, env, ctx);
    }

    // Interactive OAuth 2.1 authorization & consent routes
    if (url.pathname === "/authorize") {
      if (request.method === "GET") {
        return handleAuthorizeGet(request, env, oauth.authServer);
      }
      if (request.method === "POST") {
        return handleAuthorizePost(request, env, origin, oauth.authServer);
      }
      return new Response("Method not allowed", { status: 405 });
    }

    if (url.pathname === "/oauth/github/callback" && request.method === "GET") {
      return handleGitHubCallback(request, env, origin, oauth.authServer);
    }

    // Protocol-owned OAuth 2.1 endpoints (metadata, token, revocation, DCR)
    if (
      url.pathname === "/.well-known/oauth-authorization-server" ||
      url.pathname === "/oauth/token" ||
      url.pathname === "/oauth/register" ||
      url.pathname === "/oauth/revoke"
    ) {
      return oauth.authServer.fetch(request, env, ctx);
    }

    if (url.pathname === "/" && request.method === "GET") {
      return Response.json({
        service: "skryf",
        version: "0.1.0",
        description:
          "Cloudflare-native Obsidian-compatible Markdown vault sync engine, knowledge graph, and Remote MCP server.",
        endpoints: {
          health: "/health",
          mcp: "/mcp",
          api: "/api",
          oauthMetadata: "/.well-known/oauth-authorization-server",
          mcpResourceMetadata: "/.well-known/oauth-protected-resource/mcp",
          apiResourceMetadata: "/.well-known/oauth-protected-resource/api",
        },
      });
    }

    return new Response("Not found", { status: 404 });
  },

  async queue(batch: MessageBatch<EmbeddingJobMessage>, env: Env): Promise<void> {
    for (const message of batch.messages) {
      await processEmbeddingJob(env, message.body);
      message.ack();
    }
  },
} satisfies ExportedHandler<Env, EmbeddingJobMessage>;
