import { env } from "cloudflare:workers";
import { createExecutionContext, waitOnExecutionContext } from "cloudflare:test";
import { describe, expect, it } from "vitest";
import { createPersonalAccessToken } from "../src/auth/pat";
import worker from "../src/index";
import type { Env } from "../src/types";

function getTestEnv(): Env {
  return {
    ...(env as unknown as Env),
    OWNER_SECRET: "super-strong-test-owner-secret-12345",
    CONSENT_SECRET: "consent-signing-secret-must-be-at-least-32-chars",
  };
}

function base64Url(bytes: Uint8Array): string {
  let binary = "";
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

async function generatePkce() {
  const random = new Uint8Array(32);
  crypto.getRandomValues(random);
  const verifier = base64Url(random);
  const digest = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(verifier));
  const challenge = base64Url(new Uint8Array(digest));
  return { verifier, challenge };
}

function extractCookieHeader(res: Response): string {
  const setCookies =
    typeof res.headers.getSetCookie === "function"
      ? res.headers.getSetCookie()
      : [res.headers.get("Set-Cookie") ?? ""];
  return setCookies
    .map((c) => c.split(";")[0]?.trim())
    .filter(Boolean)
    .join("; ");
}

async function mcpRpc(
  testEnv: Env,
  token: string,
  payload: Record<string, unknown>,
): Promise<Record<string, unknown>> {
  const ctx = createExecutionContext();
  const res = await worker.fetch(
    new Request("http://localhost:8787/mcp", {
      method: "POST",
      headers: {
        Host: "localhost:8787",
        Authorization: `Bearer ${token}`,
        "Content-Type": "application/json",
        Accept: "application/json, text/event-stream",
      },
      body: JSON.stringify(payload),
    }),
    testEnv,
    ctx,
  );
  await waitOnExecutionContext(ctx);
  const raw = await res.text();
  if (res.status !== 200) {
    throw new Error(`MCP HTTP ${res.status}: ${raw} | WWW-Authenticate=${res.headers.get("WWW-Authenticate") ?? ""}`);
  }
  expect(res.status).toBe(200);
  if (res.headers.get("Content-Type")?.includes("text/event-stream")) {
    const dataLine = raw
      .split(/\r?\n/)
      .find((line) => line.startsWith("data:"));
    if (!dataLine) throw new Error(`Expected SSE data line, got: ${raw}`);
    return JSON.parse(dataLine.slice(5).trim()) as Record<string, unknown>;
  }
  return JSON.parse(raw) as Record<string, unknown>;
}

describe("OAuth 2.1 discovery, PKCE flow, scope isolation, and Remote MCP server", () => {
  it("protects /mcp with RFC 9728 401 challenge and serves discovery metadata", async () => {
    const testEnv = getTestEnv();

    const unauth = await worker.fetch(
      new Request("http://localhost:8787/mcp", { method: "POST" }),
      testEnv,
      createExecutionContext(),
    );
    expect(unauth.status).toBe(401);
    const challenge = unauth.headers.get("WWW-Authenticate") ?? "";
    expect(challenge).toContain("Bearer");
    expect(challenge).toContain("/.well-known/oauth-protected-resource/mcp");

    const prmRes = await worker.fetch(
      new Request("http://localhost:8787/.well-known/oauth-protected-resource/mcp"),
      testEnv,
      createExecutionContext(),
    );
    expect(prmRes.status).toBe(200);
    const prm = (await prmRes.json()) as { resource: string; authorization_servers: string[] };
    expect(prm.resource).toBe("http://localhost:8787/mcp");
    expect(prm.authorization_servers).toEqual(["http://localhost:8787"]);

    const asRes = await worker.fetch(
      new Request("http://localhost:8787/.well-known/oauth-authorization-server"),
      testEnv,
      createExecutionContext(),
    );
    expect(asRes.status).toBe(200);
    const asMeta = (await asRes.json()) as {
      issuer: string;
      authorization_endpoint: string;
      token_endpoint: string;
      registration_endpoint: string;
      protected_resources: string[];
    };
    expect(asMeta.issuer).toBe("http://localhost:8787");
    expect(asMeta.authorization_endpoint).toBe("http://localhost:8787/authorize");
    expect(asMeta.token_endpoint).toBe("http://localhost:8787/oauth/token");
    expect(asMeta.registration_endpoint).toBe("http://localhost:8787/oauth/register");
    expect(asMeta.protected_resources).toContain("http://localhost:8787/mcp");
    expect(asMeta.protected_resources).toContain("http://localhost:8787/api");
  });

  it("completes full DCR + PKCE (S256) + consent + token exchange + refresh + MCP tool calls", async () => {
    const testEnv = getTestEnv();
    const redirectUri = "http://127.0.0.1:43210/callback";

    // 1. Dynamic Client Registration (public client)
    const regRes = await worker.fetch(
      new Request("http://localhost:8787/oauth/register", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({
          client_name: "Test MCP Agent",
          redirect_uris: [redirectUri],
          token_endpoint_auth_method: "none",
          grant_types: ["authorization_code", "refresh_token"],
          response_types: ["code"],
        }),
      }),
      testEnv,
      createExecutionContext(),
    );
    expect(regRes.status).toBe(201);
    const client = (await regRes.json()) as { client_id: string };
    expect(client.client_id).toBeTruthy();

    // 2. GET /authorize with PKCE S256
    const pkce = await generatePkce();
    const authUrl = new URL("http://localhost:8787/authorize");
    authUrl.searchParams.set("response_type", "code");
    authUrl.searchParams.set("client_id", client.client_id);
    authUrl.searchParams.set("redirect_uri", redirectUri);
    authUrl.searchParams.set("scope", "vault:read vault:write offline_access");
    authUrl.searchParams.set("state", "xyz-state-123");
    authUrl.searchParams.set("resource", "http://localhost:8787/mcp");
    authUrl.searchParams.set("code_challenge", pkce.challenge);
    authUrl.searchParams.set("code_challenge_method", "S256");

    const getAuthRes = await worker.fetch(new Request(authUrl.toString()), testEnv, createExecutionContext());
    expect(getAuthRes.status).toBe(200);
    const html = await getAuthRes.text();
    expect(html).toContain("Test MCP Agent");
    const handleMatch = /name="handle" value="([^"]+)"/.exec(html);
    expect(handleMatch?.[1]).toBeTruthy();
    const consentHandle = handleMatch![1]!;
    const cookieHeader = extractCookieHeader(getAuthRes);
    expect(cookieHeader).toBeTruthy();

    // 3. POST /authorize approving with OWNER_SECRET
    const form = new URLSearchParams();
    form.set("handle", consentHandle);
    form.set("decision", "approve_secret");
    form.set("owner_secret", testEnv.OWNER_SECRET!);
    form.append("scope", "vault:read");
    form.append("scope", "vault:write");
    form.append("scope", "offline_access");

    const postAuthRes = await worker.fetch(
      new Request("http://localhost:8787/authorize", {
        method: "POST",
        headers: {
          "Content-Type": "application/x-www-form-urlencoded",
          Cookie: cookieHeader,
        },
        body: form.toString(),
        redirect: "manual",
      }),
      testEnv,
      createExecutionContext(),
    );
    expect(postAuthRes.status).toBe(302);
    const callbackLocation = postAuthRes.headers.get("Location") ?? "";
    const cbUrl = new URL(callbackLocation);
    expect(cbUrl.origin + cbUrl.pathname).toBe(redirectUri);
    expect(cbUrl.searchParams.get("state")).toBe("xyz-state-123");
    expect(cbUrl.searchParams.get("iss")).toBe("http://localhost:8787");
    const authCode = cbUrl.searchParams.get("code");
    expect(authCode).toBeTruthy();

    // 4. Exchange authorization code for tokens
    const tokenRes = await worker.fetch(
      new Request("http://localhost:8787/oauth/token", {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({
          grant_type: "authorization_code",
          code: authCode!,
          redirect_uri: redirectUri,
          client_id: client.client_id,
          code_verifier: pkce.verifier,
          resource: "http://localhost:8787/mcp",
        }).toString(),
      }),
      testEnv,
      createExecutionContext(),
    );
    expect(tokenRes.status).toBe(200);
    const tokens = (await tokenRes.json()) as {
      access_token: string;
      refresh_token?: string;
      scope: string;
      resource: string;
    };
    expect(tokens.access_token).toBeTruthy();
    expect(tokens.refresh_token).toBeTruthy();
    expect(tokens.resource).toBe("http://localhost:8787/mcp");

    // 5. Refresh token rotation works
    const refreshRes = await worker.fetch(
      new Request("http://localhost:8787/oauth/token", {
        method: "POST",
        headers: { "Content-Type": "application/x-www-form-urlencoded" },
        body: new URLSearchParams({
          grant_type: "refresh_token",
          refresh_token: tokens.refresh_token!,
          client_id: client.client_id,
        }).toString(),
      }),
      testEnv,
      createExecutionContext(),
    );
    expect(refreshRes.status).toBe(200);
    const rotated = (await refreshRes.json()) as { access_token: string; refresh_token: string };
    expect(rotated.access_token).toBeTruthy();
    expect(rotated.refresh_token).not.toBe(tokens.refresh_token);

    // 6. Call MCP tools/list with full write OAuth token
    const listFull = await mcpRpc(testEnv, rotated.access_token, {
      jsonrpc: "2.0",
      id: 1,
      method: "tools/list",
    });
    const fullTools = (
      (listFull.result as { tools: Array<{ name: string }> })?.tools ?? []
    ).map((t) => t.name);
    expect(fullTools).toContain("search_notes");
    expect(fullTools).toContain("write_note");
    expect(fullTools).toContain("move_note");
    expect(fullTools).toContain("delete_note");

    // 7. Write a note, read it back, and explore graph over MCP
    const writeResp = await mcpRpc(testEnv, rotated.access_token, {
      jsonrpc: "2.0",
      id: 2,
      method: "tools/call",
      params: {
        name: "write_note",
        arguments: {
          path: "Projects/Skryf.md",
          content: "# Skryf\nBuilding on Cloudflare Workers with [[MCP]].\n",
        },
      },
    });
    expect((writeResp.result as { isError?: boolean })?.isError).not.toBe(true);

    await mcpRpc(testEnv, rotated.access_token, {
      jsonrpc: "2.0",
      id: 3,
      method: "tools/call",
      params: {
        name: "write_note",
        arguments: {
          path: "Docs/MCP.md",
          content: "# MCP\nConnects any AI agent to our vault.\n",
        },
      },
    });

    const readResp = await mcpRpc(testEnv, rotated.access_token, {
      jsonrpc: "2.0",
      id: 4,
      method: "tools/call",
      params: {
        name: "read_note",
        arguments: { path: "MCP" },
      },
    });
    const readText = (
      (readResp.result as { content: Array<{ text: string }> })?.content[0]?.text ?? ""
    );
    const parsedRead = JSON.parse(readText) as {
      path: string;
      backlinks: Array<{ sourcePath: string }>;
    };
    expect(parsedRead.path).toBe("Docs/MCP.md");
    expect(parsedRead.backlinks[0]?.sourcePath).toBe("Projects/Skryf.md");

    // 8. Read-only PAT via Bearer auth CANNOT see write/delete/move tools
    const readOnlyPat = await createPersonalAccessToken(testEnv.DB, {
      name: "readonly-agent",
      scopes: ["vault:read"],
    });
    const listReadOnly = await mcpRpc(testEnv, readOnlyPat.token, {
      jsonrpc: "2.0",
      id: 5,
      method: "tools/list",
    });
    const readOnlyTools = (
      (listReadOnly.result as { tools: Array<{ name: string }> })?.tools ?? []
    ).map((t) => t.name);
    expect(readOnlyTools).toContain("search_notes");
    expect(readOnlyTools).toContain("read_note");
    expect(readOnlyTools).not.toContain("write_note");
    expect(readOnlyTools).not.toContain("move_note");
    expect(readOnlyTools).not.toContain("delete_note");
    expect(readOnlyTools).not.toContain("append_to_note");

    // 9. Audience isolation: an access token issued for /mcp is rejected at /api!
    const crossAudRes = await worker.fetch(
      new Request("http://localhost:8787/api/sync/tree", {
        headers: { Authorization: `Bearer ${rotated.access_token}` },
      }),
      testEnv,
      createExecutionContext(),
    );
    expect(crossAudRes.status).toBe(401);
  });

  it("responds to CORS preflight OPTIONS without requiring auth and exposes Skryf sync headers", async () => {
    const testEnv = getTestEnv();
    const res = await worker.fetch(
      new Request("http://localhost:8787/api/sync/file/Notes/Test.md", {
        method: "OPTIONS",
        headers: {
          Origin: "https://client.example.com",
          "Access-Control-Request-Method": "PUT",
          "Access-Control-Request-Headers": "Authorization, X-Base-Sha256",
        },
      }),
      testEnv,
      createExecutionContext(),
    );
    expect(res.status).toBe(204);
    expect(res.headers.get("Access-Control-Allow-Origin")).toBe("https://client.example.com");
    expect(res.headers.get("Access-Control-Expose-Headers")).toContain("X-Skryf-Sha256");
    expect(res.headers.get("Access-Control-Allow-Headers")).toContain("X-Base-Sha256");
  });

  it("trampolines /oauth/mobile-callback strictly to com.dubiza.skryf://oauth2redirect", async () => {
    const testEnv = getTestEnv();
    const res = await worker.fetch(
      new Request(
        "http://localhost:8787/oauth/mobile-callback?code=abc123&state=xyz&iss=https%3A%2F%2Fskryf.example.com&redirect=https%3A%2F%2Fevil.example.com",
      ),
      testEnv,
      createExecutionContext(),
    );
    expect(res.status).toBe(302);
    const location = res.headers.get("Location") ?? "";
    expect(location.startsWith("com.dubiza.skryf://oauth2redirect?")).toBe(true);
    const parsed = new URL(location);
    expect(parsed.searchParams.get("code")).toBe("abc123");
    expect(parsed.searchParams.get("state")).toBe("xyz");
    expect(parsed.searchParams.get("iss")).toBe("https://skryf.example.com");
    expect(parsed.searchParams.get("redirect")).toBeNull();
  });
});

