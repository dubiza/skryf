-- Skryf Phase 1 D1 SQLite Schema
-- Source of truth for note contents remains plain Markdown files in R2 under vault/<path>.
-- All index tables (notes_meta, note_links, note_tags, notes_fts) are disposable and rebuildable.

CREATE TABLE IF NOT EXISTS files (
  path TEXT PRIMARY KEY,
  sha256 TEXT NOT NULL,
  size INTEGER NOT NULL,
  mime_type TEXT NOT NULL,
  is_markdown INTEGER NOT NULL DEFAULT 1,
  mtime_ms INTEGER NOT NULL,
  updated_at INTEGER NOT NULL,
  deleted INTEGER NOT NULL DEFAULT 0,
  last_seq INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_files_deleted_updated ON files(deleted, updated_at DESC);

CREATE TABLE IF NOT EXISTS changes (
  seq INTEGER PRIMARY KEY AUTOINCREMENT,
  path TEXT NOT NULL,
  op TEXT NOT NULL CHECK (op IN ('upsert', 'delete', 'move')),
  old_path TEXT,
  prev_sha256 TEXT,
  new_sha256 TEXT,
  actor TEXT NOT NULL,
  created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_changes_path_seq ON changes(path, seq DESC);

CREATE TABLE IF NOT EXISTS notes_meta (
  path TEXT PRIMARY KEY,
  title TEXT NOT NULL,
  basename TEXT NOT NULL,
  aliases_json TEXT NOT NULL DEFAULT '[]',
  frontmatter_json TEXT NOT NULL DEFAULT '{}',
  headings_json TEXT NOT NULL DEFAULT '[]',
  tasks_json TEXT NOT NULL DEFAULT '[]',
  word_count INTEGER NOT NULL DEFAULT 0,
  chunk_count INTEGER NOT NULL DEFAULT 0,
  embedded_sha256 TEXT,
  embedding_status TEXT NOT NULL DEFAULT 'pending' CHECK (embedding_status IN ('pending', 'ready', 'skipped', 'error')),
  embedding_error TEXT
);

CREATE INDEX IF NOT EXISTS idx_notes_meta_basename ON notes_meta(LOWER(basename));
CREATE INDEX IF NOT EXISTS idx_notes_meta_embedding_status ON notes_meta(embedding_status);

CREATE TABLE IF NOT EXISTS note_links (
  id INTEGER PRIMARY KEY AUTOINCREMENT,
  source_path TEXT NOT NULL,
  target_raw TEXT NOT NULL,
  target_path TEXT,
  heading TEXT,
  alias TEXT,
  is_embed INTEGER NOT NULL DEFAULT 0,
  line_number INTEGER NOT NULL,
  snippet TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_note_links_source ON note_links(source_path);
CREATE INDEX IF NOT EXISTS idx_note_links_target ON note_links(target_path);
CREATE INDEX IF NOT EXISTS idx_note_links_target_raw ON note_links(LOWER(target_raw));

CREATE TABLE IF NOT EXISTS note_tags (
  path TEXT NOT NULL,
  tag TEXT NOT NULL,
  PRIMARY KEY (path, tag)
);

CREATE INDEX IF NOT EXISTS idx_note_tags_tag ON note_tags(tag);

CREATE VIRTUAL TABLE IF NOT EXISTS notes_fts USING fts5(
  path UNINDEXED,
  title,
  aliases,
  headings,
  tags,
  body,
  tokenize = 'porter unicode61'
);

CREATE TABLE IF NOT EXISTS api_tokens (
  id TEXT PRIMARY KEY,
  token_hash TEXT NOT NULL UNIQUE,
  name TEXT NOT NULL,
  scopes_json TEXT NOT NULL,
  allowed_prefix TEXT,
  created_at INTEGER NOT NULL,
  expires_at INTEGER,
  last_used_at INTEGER,
  revoked_at INTEGER
);

CREATE TABLE IF NOT EXISTS auth_rate_limits (
  ip_key TEXT PRIMARY KEY,
  failures INTEGER NOT NULL,
  window_start INTEGER NOT NULL
);
