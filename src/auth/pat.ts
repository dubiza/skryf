import { sha256Hex } from "../storage/embeddings";
import type { AuthProps, VaultScope } from "../types";
import { VAULT_SCOPES } from "../types";

export const PAT_PREFIX = "skryf_pat_";

export interface ApiTokenRow {
  id: string;
  token_hash: string;
  name: string;
  scopes_json: string;
  allowed_prefix: string | null;
  created_at: number;
  expires_at: number | null;
  last_used_at: number | null;
  revoked_at: number | null;
}

export interface PublicApiTokenInfo {
  id: string;
  name: string;
  scopes: string[];
  allowedPrefix: string | null;
  createdAt: number;
  expiresAt: number | null;
  lastUsedAt: number | null;
  revokedAt: number | null;
}

function randomBase64Url(byteLength: number): string {
  const bytes = new Uint8Array(byteLength);
  crypto.getRandomValues(bytes);
  let binary = "";
  for (const b of bytes) {
    binary += String.fromCharCode(b);
  }
  return btoa(binary).replace(/\+/g, "-").replace(/\//g, "_").replace(/=+$/, "");
}

export async function constantTimeStringEqual(a: string, b: string): Promise<boolean> {
  const encoder = new TextEncoder();
  const [digestA, digestB] = await Promise.all([
    crypto.subtle.digest("SHA-256", encoder.encode(a)),
    crypto.subtle.digest("SHA-256", encoder.encode(b)),
  ]);
  return crypto.subtle.timingSafeEqual(digestA, digestB);
}

export function sanitizeScopes(scopes: readonly string[]): VaultScope[] {
  const allowed = new Set<string>(VAULT_SCOPES);
  const filtered = scopes.filter((s): s is VaultScope => allowed.has(s));
  return Array.from(new Set(filtered));
}

export async function createPersonalAccessToken(
  db: D1Database,
  input: {
    name: string;
    scopes: string[];
    allowedPrefix?: string | null;
    expiresInDays?: number | null;
  },
): Promise<{ token: string; info: PublicApiTokenInfo }> {
  const id = crypto.randomUUID();
  const rawToken = `${PAT_PREFIX}${randomBase64Url(32)}`;
  const tokenHash = await sha256Hex(rawToken);
  const scopes = sanitizeScopes(input.scopes).filter((s) => s !== "offline_access");
  if (scopes.length === 0) {
    throw new Error("At least one valid vault scope is required");
  }
  const now = Date.now();
  const expiresAt =
    input.expiresInDays && input.expiresInDays > 0
      ? now + Math.floor(input.expiresInDays * 86_400_000)
      : null;
  const allowedPrefix = input.allowedPrefix?.trim().replace(/^\/+/, "") || null;

  await db
    .prepare(
      `INSERT INTO api_tokens (id, token_hash, name, scopes_json, allowed_prefix, created_at, expires_at)
       VALUES (?, ?, ?, ?, ?, ?, ?)`,
    )
    .bind(id, tokenHash, input.name.trim(), JSON.stringify(scopes), allowedPrefix, now, expiresAt)
    .run();

  return {
    token: rawToken,
    info: {
      id,
      name: input.name.trim(),
      scopes,
      allowedPrefix,
      createdAt: now,
      expiresAt,
      lastUsedAt: null,
      revokedAt: null,
    },
  };
}

export async function verifyPersonalAccessToken(
  db: D1Database,
  token: string,
): Promise<{
  userId: string;
  scope: string[];
  expiresAt?: number;
  props: AuthProps;
} | null> {
  if (!token.startsWith(PAT_PREFIX)) return null;

  const tokenHash = await sha256Hex(token);
  const row = await db
    .prepare(`SELECT * FROM api_tokens WHERE token_hash = ?`)
    .bind(tokenHash)
    .first<ApiTokenRow>();

  if (!row || row.revoked_at !== null) return null;
  const now = Date.now();
  if (row.expires_at !== null && row.expires_at <= now) return null;

  let scopes: string[] = [];
  try {
    const parsed = JSON.parse(row.scopes_json);
    if (Array.isArray(parsed)) {
      scopes = parsed.filter((s): s is string => typeof s === "string");
    }
  } catch {
    return null;
  }

  // Opportunistically update last_used_at without failing auth on contention
  await db
    .prepare(`UPDATE api_tokens SET last_used_at = ? WHERE id = ?`)
    .bind(now, row.id)
    .run()
    .catch(() => {});

  return {
    userId: "owner",
    scope: scopes,
    expiresAt: row.expires_at !== null ? Math.floor(row.expires_at / 1000) : undefined,
    props: {
      userId: "owner",
      actor: `pat:${row.name}`,
      scopes,
      allowedPrefix: row.allowed_prefix,
    },
  };
}

export async function listPersonalAccessTokens(db: D1Database): Promise<PublicApiTokenInfo[]> {
  const res = await db
    .prepare(
      `SELECT id, name, scopes_json, allowed_prefix, created_at, expires_at, last_used_at, revoked_at
       FROM api_tokens ORDER BY created_at DESC`,
    )
    .all<Omit<ApiTokenRow, "token_hash">>();

  return res.results.map((r) => ({
    id: r.id,
    name: r.name,
    scopes: JSON.parse(r.scopes_json) as string[],
    allowedPrefix: r.allowed_prefix,
    createdAt: r.created_at,
    expiresAt: r.expires_at,
    lastUsedAt: r.last_used_at,
    revokedAt: r.revoked_at,
  }));
}

export async function revokePersonalAccessToken(db: D1Database, id: string): Promise<boolean> {
  const result = await db
    .prepare(`UPDATE api_tokens SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL`)
    .bind(Date.now(), id)
    .run();
  return (result.meta.changes ?? 0) > 0;
}
