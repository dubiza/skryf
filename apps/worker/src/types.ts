export {
  VAULT_SCOPES,
  hasScope,
  isPathAllowed,
  type ChangeRecord,
  type FileRecord,
  type NoteChunk,
  type ParsedHeading,
  type ParsedMarkdownNote,
  type ParsedTask,
  type ParsedWikiLink,
  type VaultScope,
} from "@skryf/core";

export interface AuthProps {
  userId: string;
  actor: string;
  scopes: string[];
  allowedPrefix?: string | null;
}

export interface EmbeddingJobMessage {
  path: string;
  sha256: string;
  op: "upsert" | "delete";
  previousChunkCount?: number;
}

export interface Env {
  DB: D1Database;
  VAULT_BUCKET: R2Bucket;
  OAUTH_KV: KVNamespace;

  // Optional async semantic search / voice transcription bindings
  AI?: Ai;
  VECTORIZE?: VectorizeIndex;
  EMBEDDING_QUEUE?: Queue<EmbeddingJobMessage>;

  // Optional canonical public URL (e.g. https://skryf.yourdomain.com)
  PUBLIC_URL?: string;

  // Auth secrets (configured via `wrangler secret put` or `.dev.vars`)
  OWNER_SECRET?: string;
  CONSENT_SECRET?: string;
  GITHUB_CLIENT_ID?: string;
  GITHUB_CLIENT_SECRET?: string;
  ALLOWED_GITHUB_USERS?: string;
}
