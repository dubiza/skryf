import {
  AuthorizationError,
  CimdFetchError,
  type ConsentDescription,
  type OAuthAuthorizationServer,
} from "@cloudflare/workers-oauth-provider";
import type { Env } from "../types";
import { VAULT_SCOPES } from "../types";
import { constantTimeStringEqual, sanitizeScopes } from "./pat";

const MAX_AUTH_FAILURES = 5;
const RATE_LIMIT_WINDOW_MS = 15 * 60 * 1000;

function escapeHtml(value: string): string {
  return value.replace(/[&<>"']/g, (char) => `&#${char.charCodeAt(0)};`);
}

function getClientIpKey(request: Request): string {
  const cfIp = request.headers.get("CF-Connecting-IP");
  if (cfIp) return cfIp.trim();
  const forwarded = request.headers.get("X-Forwarded-For")?.split(",")[0]?.trim();
  return forwarded || "unknown";
}

async function isRateLimited(db: D1Database, ipKey: string): Promise<boolean> {
  const now = Date.now();
  const row = await db
    .prepare(`SELECT failures, window_start FROM auth_rate_limits WHERE ip_key = ?`)
    .bind(ipKey)
    .first<{ failures: number; window_start: number }>();
  if (!row) return false;
  if (now - row.window_start > RATE_LIMIT_WINDOW_MS) {
    await db.prepare(`DELETE FROM auth_rate_limits WHERE ip_key = ?`).bind(ipKey).run();
    return false;
  }
  return row.failures >= MAX_AUTH_FAILURES;
}

async function recordAuthFailure(db: D1Database, ipKey: string): Promise<void> {
  const now = Date.now();
  const existing = await db
    .prepare(`SELECT failures, window_start FROM auth_rate_limits WHERE ip_key = ?`)
    .bind(ipKey)
    .first<{ failures: number; window_start: number }>();
  if (!existing || now - existing.window_start > RATE_LIMIT_WINDOW_MS) {
    await db
      .prepare(
        `INSERT INTO auth_rate_limits (ip_key, failures, window_start)
         VALUES (?, 1, ?)
         ON CONFLICT(ip_key) DO UPDATE SET failures = 1, window_start = excluded.window_start`,
      )
      .bind(ipKey, now)
      .run();
    return;
  }
  await db
    .prepare(`UPDATE auth_rate_limits SET failures = failures + 1 WHERE ip_key = ?`)
    .bind(ipKey)
    .run();
}

async function clearAuthFailures(db: D1Database, ipKey: string): Promise<void> {
  await db.prepare(`DELETE FROM auth_rate_limits WHERE ip_key = ?`).bind(ipKey).run();
}

function isGitHubAuthConfigured(env: Env): boolean {
  return Boolean(env.GITHUB_CLIENT_ID && env.GITHUB_CLIENT_SECRET && env.ALLOWED_GITHUB_USERS);
}

function getAllowedGitHubUsers(env: Env): Set<string> {
  return new Set(
    (env.ALLOWED_GITHUB_USERS ?? "")
      .split(",")
      .map((u) => u.trim().toLowerCase())
      .filter(Boolean),
  );
}

const SCOPE_LABELS: Record<string, string> = {
  "vault:read": "Read notes, search, and explore the knowledge graph",
  "vault:append": "Append entries to Daily Notes and Inbox",
  "vault:write": "Create, edit, move/rename, and delete notes",
  "vault:admin": "Manage access tokens and trigger full re-indexing",
  offline_access: "Stay connected (refresh tokens)",
};

function renderConsentHtml(params: {
  details: ConsentDescription;
  handle: string;
  hasGitHub: boolean;
  hasOwnerSecret: boolean;
  errorMessage?: string;
}): string {
  const { details, handle, hasGitHub, hasOwnerSecret, errorMessage } = params;
  const name = escapeHtml(details.clientName);
  const originLine = details.clientDomain
    ? `Verified domain: <strong>${escapeHtml(details.clientDomain)}</strong>`
    : "Self-registered client (display name is unverified).";
  const redirectHost = escapeHtml(details.redirectHost);

  const requestedSet = new Set(details.scope.length > 0 ? details.scope : ["vault:read"]);
  const scopeInputs = VAULT_SCOPES.map((scope) => {
    const checked = requestedSet.has(scope) ? "checked" : "";
    const label = escapeHtml(SCOPE_LABELS[scope] ?? scope);
    return `<label class="scope-item">
      <input type="checkbox" name="scope" value="${escapeHtml(scope)}" ${checked}>
      <span><strong>${escapeHtml(scope)}</strong><br><small>${label}</small></span>
    </label>`;
  }).join("");

  const loopbackWarning = details.redirectIsLoopback
    ? `<div class="warn">This sends tokens to a local app on your computer (<code>${redirectHost}</code>). Only approve if you initiated this sign-in.</div>`
    : "";

  const errorBanner = errorMessage
    ? `<div class="err">${escapeHtml(errorMessage)}</div>`
    : "";

  const ownerSecretSection = hasOwnerSecret
    ? `<div class="auth-block">
        <label for="owner_secret">Owner Secret</label>
        <input id="owner_secret" name="owner_secret" type="password" autocomplete="current-password" placeholder="Enter your OWNER_SECRET">
        <button type="submit" name="decision" value="approve_secret" class="btn-primary">Approve with Owner Secret</button>
      </div>`
    : "";

  const githubSection = hasGitHub
    ? `<div class="auth-block">
        <button type="submit" name="decision" value="approve_github" class="btn-secondary">Approve &amp; Sign in with GitHub</button>
      </div>`
    : "";

  return `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Authorize ${name} — Skryf</title>
<style>
  :root { color-scheme: light dark; font-family: system-ui, -apple-system, sans-serif; }
  body { margin: 0; padding: 24px; display: flex; justify-content: center; background: #0f172a; color: #f1f5f9; }
  .card { width: 100%; max-width: 460px; background: #1e293b; border: 1px solid #334155; border-radius: 14px; padding: 28px; box-shadow: 0 20px 50px rgba(0,0,0,.35); }
  h1 { margin: 0 0 8px; font-size: 1.35rem; }
  p.meta { margin: 4px 0; color: #cbd5e1; font-size: .92rem; }
  .warn { margin: 14px 0; padding: 10px 12px; border-radius: 8px; background: #451a03; border: 1px solid #d97706; color: #fde68a; font-size: .88rem; }
  .err { margin: 14px 0; padding: 10px 12px; border-radius: 8px; background: #450a0a; border: 1px solid #ef4444; color: #fecaca; font-size: .88rem; }
  .scopes { margin: 18px 0; display: grid; gap: 8px; }
  .scope-item { display: flex; gap: 10px; align-items: flex-start; padding: 9px 10px; background: #0f172a; border: 1px solid #334155; border-radius: 8px; font-size: .88rem; cursor: pointer; }
  .scope-item small { color: #94a3b8; }
  .auth-block { margin-top: 14px; display: grid; gap: 8px; }
  input[type="password"] { padding: 10px 12px; border-radius: 8px; border: 1px solid #475569; background: #0f172a; color: #f8fafc; font-size: .95rem; }
  button { padding: 10px 14px; border-radius: 8px; border: none; font-weight: 600; font-size: .95rem; cursor: pointer; }
  .btn-primary { background: #38bdf8; color: #0f172a; }
  .btn-secondary { background: #f8fafc; color: #0f172a; }
  .btn-deny { width: 100%; margin-top: 12px; background: transparent; border: 1px solid #475569; color: #cbd5e1; }
</style>
</head>
<body>
  <main class="card">
    <h1>Authorize ${name}</h1>
    <p class="meta">${originLine}</p>
    <p class="meta">Redirect destination: <strong>${redirectHost}</strong></p>
    ${loopbackWarning}
    ${errorBanner}
    <form method="post" action="/authorize">
      <input type="hidden" name="handle" value="${escapeHtml(handle)}">
      <div class="scopes">${scopeInputs}</div>
      ${ownerSecretSection}
      ${githubSection}
      <button type="submit" name="decision" value="deny" class="btn-deny">Deny</button>
    </form>
  </main>
</body>
</html>`;
}

function handleOAuthError(error: unknown): Response {
  if (error instanceof AuthorizationError) {
    if (error.redirectTo) {
      return Response.redirect(error.redirectTo, 302);
    }
    return new Response(error.description, {
      status: 400,
      headers: { "Content-Type": "text/plain; charset=utf-8" },
    });
  }
  if (error instanceof CimdFetchError) {
    return new Response("Unable to verify OAuth client metadata document.", {
      status: 400,
      headers: { "Content-Type": "text/plain; charset=utf-8" },
    });
  }
  throw error;
}

export async function handleAuthorizeGet(
  request: Request,
  env: Env,
  authServer: OAuthAuthorizationServer<Env>,
): Promise<Response> {
  const hasGitHub = isGitHubAuthConfigured(env);
  const hasOwnerSecret = Boolean(env.OWNER_SECRET && env.OWNER_SECRET.length >= 16);
  if (!hasGitHub && !hasOwnerSecret) {
    return new Response(
      "Authentication is not configured. Set OWNER_SECRET or GitHub OAuth secrets.",
      { status: 503, headers: { "Content-Type": "text/plain; charset=utf-8" } },
    );
  }

  try {
    const oauth = authServer.getOAuthApi(env);
    const authRequest = await oauth.parseAuthRequest(request);
    // Describe BEFORE beginConsent so invalid client lookups leave nothing in KV.
    const details = await oauth.describeConsent(authRequest);
    const consent = await oauth.beginConsent(authRequest);
    const headers = new Headers(consent.headers);
    headers.set("Content-Type", "text/html; charset=utf-8");
    return new Response(
      renderConsentHtml({
        details,
        handle: consent.handle,
        hasGitHub,
        hasOwnerSecret,
      }),
      { status: 200, headers },
    );
  } catch (error) {
    return handleOAuthError(error);
  }
}

export async function handleAuthorizePost(
  request: Request,
  env: Env,
  origin: string,
  authServer: OAuthAuthorizationServer<Env>,
): Promise<Response> {
  const hasGitHub = isGitHubAuthConfigured(env);
  const hasOwnerSecret = Boolean(env.OWNER_SECRET && env.OWNER_SECRET.length >= 16);
  if (!hasGitHub && !hasOwnerSecret) {
    return new Response(
      "Authentication is not configured. Set OWNER_SECRET or GitHub OAuth secrets.",
      { status: 503, headers: { "Content-Type": "text/plain; charset=utf-8" } },
    );
  }

  try {
    const oauth = authServer.getOAuthApi(env);
    const form = await request.formData();
    const handle = String(form.get("handle") ?? "");
    const decision = String(form.get("decision") ?? "deny");

    if (!handle) {
      return new Response("Missing consent handle", { status: 400 });
    }

    if (decision === "deny") {
      const denied = await oauth.denyConsent(request, handle);
      const headers = new Headers(denied.headers);
      headers.set("Location", denied.redirectTo);
      return new Response(null, { status: 302, headers });
    }

    const selectedScopes = sanitizeScopes(form.getAll("scope").map(String));
    const grantedScopes = selectedScopes.length > 0 ? selectedScopes : ["vault:read"];

    if (decision === "approve_github") {
      if (!hasGitHub) {
        return new Response("GitHub sign-in is not configured.", { status: 400 });
      }
      const approved = await oauth.approveConsent(request, handle, {
        scope: grantedScopes,
      });
      const upstream = await oauth.beginUpstream(approved.request, {
        data: { provider: "github" },
        headers: approved.headers,
      });
      const ghUrl = new URL("https://github.com/login/oauth/authorize");
      ghUrl.searchParams.set("client_id", env.GITHUB_CLIENT_ID!);
      ghUrl.searchParams.set("redirect_uri", `${origin}/oauth/github/callback`);
      ghUrl.searchParams.set("scope", "read:user");
      ghUrl.searchParams.set("state", upstream.state);
      const headers = new Headers(upstream.headers);
      headers.set("Location", ghUrl.toString());
      return new Response(null, { status: 302, headers });
    }

    if (decision === "approve_secret") {
      if (!hasOwnerSecret) {
        return new Response("Owner secret sign-in is not configured.", { status: 400 });
      }
      const ipKey = getClientIpKey(request);
      if (await isRateLimited(env.DB, ipKey)) {
        return new Response("Too many failed login attempts. Try again later.", { status: 429 });
      }

      const submittedSecret = String(form.get("owner_secret") ?? "");
      const ok =
        submittedSecret.length > 0 &&
        (await constantTimeStringEqual(submittedSecret, env.OWNER_SECRET!));

      if (!ok) {
        await recordAuthFailure(env.DB, ipKey);
        return new Response("Invalid owner secret. Go back and restart authorization.", {
          status: 401,
          headers: { "Content-Type": "text/plain; charset=utf-8" },
        });
      }

      await clearAuthFailures(env.DB, ipKey);
      const remember =
        env.CONSENT_SECRET && env.CONSENT_SECRET.length >= 32
          ? { secret: env.CONSENT_SECRET, subject: "owner" }
          : undefined;

      const approved = await oauth.approveConsent(request, handle, {
        scope: grantedScopes,
        remember,
      });

      const { redirectTo } = await oauth.completeAuthorization({
        request: approved.request,
        userId: "owner",
        metadata: { method: "owner_secret" },
        scope: approved.request.scope,
        props: {
          userId: "owner",
          actor: "oauth:owner",
          scopes: approved.request.scope,
          allowedPrefix: null,
        },
      });
      const headers = new Headers(approved.headers);
      headers.set("Location", redirectTo);
      return new Response(null, { status: 302, headers });
    }

    return new Response("Unsupported consent action", { status: 400 });
  } catch (error) {
    return handleOAuthError(error);
  }
}

export async function handleGitHubCallback(
  request: Request,
  env: Env,
  origin: string,
  authServer: OAuthAuthorizationServer<Env>,
): Promise<Response> {
  if (!isGitHubAuthConfigured(env)) {
    return new Response("GitHub OAuth is not configured.", { status: 503 });
  }

  try {
    const oauth = authServer.getOAuthApi(env);
    const url = new URL(request.url);
    const ghError = url.searchParams.get("error");
    const resumed = await oauth.finishUpstream<{ provider: string }>(request);

    if (ghError) {
      const deniedUrl = new URL(resumed.request.redirectUri);
      deniedUrl.searchParams.set("error", "access_denied");
      deniedUrl.searchParams.set("state", resumed.request.state);
      if (resumed.request.issuer) deniedUrl.searchParams.set("iss", resumed.request.issuer);
      const headers = new Headers(resumed.headers);
      headers.set("Location", deniedUrl.toString());
      return new Response(null, { status: 302, headers });
    }

    const code = url.searchParams.get("code");
    if (!code) {
      return new Response("Missing GitHub authorization code", { status: 400 });
    }

    const tokenRes = await fetch("https://github.com/login/oauth/access_token", {
      method: "POST",
      headers: {
        Accept: "application/json",
        "Content-Type": "application/json",
      },
      body: JSON.stringify({
        client_id: env.GITHUB_CLIENT_ID,
        client_secret: env.GITHUB_CLIENT_SECRET,
        code,
        redirect_uri: `${origin}/oauth/github/callback`,
      }),
    });

    if (!tokenRes.ok) {
      return new Response("Failed to exchange GitHub authorization code", { status: 502 });
    }
    const tokenJson = (await tokenRes.json()) as { access_token?: string };
    if (!tokenJson.access_token) {
      return new Response("GitHub did not return an access token", { status: 401 });
    }

    const userRes = await fetch("https://api.github.com/user", {
      headers: {
        Authorization: `Bearer ${tokenJson.access_token}`,
        "User-Agent": "skryf-oauth",
        Accept: "application/vnd.github+json",
      },
    });
    if (!userRes.ok) {
      return new Response("Failed to fetch GitHub user profile", { status: 502 });
    }

    const ghUser = (await userRes.json()) as { id?: number; login?: string };
    const login = (ghUser.login ?? "").toLowerCase();
    const allowed = getAllowedGitHubUsers(env);
    if (!login || !allowed.has(login)) {
      return new Response("GitHub account is not authorized to access this vault.", {
        status: 403,
        headers: { "Content-Type": "text/plain; charset=utf-8" },
      });
    }

    const userId = `gh-${ghUser.id ?? login}`;
    const { redirectTo } = await oauth.completeAuthorization({
      request: resumed.request,
      userId,
      metadata: { method: "github", login },
      scope: resumed.request.scope,
      props: {
        userId,
        actor: `oauth:${login}`,
        scopes: resumed.request.scope,
        allowedPrefix: null,
      },
    });
    const headers = new Headers(resumed.headers);
    headers.set("Location", redirectTo);
    return new Response(null, { status: 302, headers });
  } catch (error) {
    return handleOAuthError(error);
  }
}

const MOBILE_OAUTH_CALLBACK = "com.dubiza.skryf://oauth2redirect";
const ALLOWED_MOBILE_OAUTH_PARAMS = ["code", "state", "iss", "error", "error_description"] as const;

/**
 * HTTPS trampoline for native Android OAuth 2.1 PKCE sign-in.
 * Hardcoded to `com.dubiza.skryf://oauth2redirect` so it can never act as an open redirector.
 */
export function handleMobileCallback(request: Request): Response {
  const reqUrl = new URL(request.url);
  const target = new URL(MOBILE_OAUTH_CALLBACK);
  for (const key of ALLOWED_MOBILE_OAUTH_PARAMS) {
    const val = reqUrl.searchParams.get(key);
    if (val !== null) {
      target.searchParams.set(key, val);
    }
  }
  const location = target.toString();
  const escaped = escapeHtml(location);
  const html = `<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Returning to Skryf</title>
<style>
  body { font-family: system-ui, -apple-system, sans-serif; display: grid; place-items: center; min-height: 100vh; margin: 0; background: #0f172a; color: #f8fafc; }
  .card { max-width: 360px; padding: 24px; border-radius: 14px; background: #1e293b; border: 1px solid #334155; text-align: center; }
  a.btn { display: inline-block; margin-top: 14px; padding: 10px 18px; border-radius: 8px; background: #38bdf8; color: #0f172a; font-weight: 600; text-decoration: none; }
</style>
</head>
<body>
  <main class="card">
    <h1>Returning to Skryf</h1>
    <p>Tap below if the app did not open automatically.</p>
    <a class="btn" href="${escaped}">Open Skryf</a>
  </main>
</body>
</html>`;
  return new Response(html, {
    status: 302,
    headers: {
      Location: location,
      "Content-Type": "text/html; charset=utf-8",
      "Cache-Control": "no-store",
    },
  });
}

