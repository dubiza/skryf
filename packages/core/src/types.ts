export const VAULT_SCOPES = [
  "vault:read",
  "vault:append",
  "vault:write",
  "vault:admin",
  "offline_access",
] as const;

export type VaultScope = (typeof VAULT_SCOPES)[number];

export interface ParsedHeading {
  level: number;
  text: string;
  line: number;
  offset: number;
}

export interface ParsedWikiLink {
  raw: string;
  targetRaw: string;
  heading: string | null;
  alias: string | null;
  isEmbed: boolean;
  lineNumber: number;
  snippet: string;
}

export interface ParsedTask {
  text: string;
  completed: boolean;
  lineNumber: number;
}

export interface ParsedMarkdownNote {
  path: string;
  basename: string;
  title: string;
  frontmatter: Record<string, unknown>;
  body: string;
  bodyOffset: number;
  headings: ParsedHeading[];
  links: ParsedWikiLink[];
  tags: string[];
  aliases: string[];
  tasks: ParsedTask[];
  wordCount: number;
}

export interface NoteChunk {
  index: number;
  heading: string;
  startLine: number;
  endLine: number;
  text: string;
  embeddingText: string;
}

export interface FileRecord {
  path: string;
  sha256: string;
  size: number;
  mime_type: string;
  is_markdown: number;
  mtime_ms: number;
  updated_at: number;
  deleted: number;
  last_seq: number;
}

export interface ChangeRecord {
  seq: number;
  path: string;
  op: "upsert" | "delete" | "move";
  old_path: string | null;
  prev_sha256: string | null;
  new_sha256: string | null;
  actor: string;
  created_at: number;
}

export function hasScope(grantedScopes: readonly string[], required: VaultScope): boolean {
  if (grantedScopes.includes("vault:admin")) return true;
  switch (required) {
    case "vault:admin":
      return false;
    case "vault:write":
      return grantedScopes.includes("vault:write");
    case "vault:append":
      return grantedScopes.includes("vault:append") || grantedScopes.includes("vault:write");
    case "vault:read":
      return (
        grantedScopes.includes("vault:read") ||
        grantedScopes.includes("vault:append") ||
        grantedScopes.includes("vault:write")
      );
    case "offline_access":
      return grantedScopes.includes("offline_access");
  }
}

/**
 * Enforces folder-boundary prefix matching so allowedPrefix "Inbox" matches
 * "Inbox" and "Inbox/note.md" but never "Inbox2/secret.md".
 */
export function isPathAllowed(path: string, allowedPrefix?: string | null): boolean {
  if (!allowedPrefix) return true;
  const cleanPrefix = allowedPrefix.trim().replace(/^\/+|\/+$/g, "");
  if (!cleanPrefix) return true;
  const cleanPath = path.replace(/^\/+/, "");
  return cleanPath === cleanPrefix || cleanPath.startsWith(`${cleanPrefix}/`);
}
