import {
  buildKnownPathsIndex,
  resolveWikiLinkTarget,
  rewriteWikiLinksOnMove,
  stripMdExtension,
} from "../markdown/links";
import { threeWayMergeMarkdown } from "../markdown/merge";
import { getBasenameWithoutMd, parseMarkdownNote } from "../markdown/parser";
import type { ChangeRecord, Env, FileRecord } from "../types";
import { scheduleEmbeddingJob, sha256Hex } from "./embeddings";

export class VaultPathError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "VaultPathError";
  }
}

export class VaultConflictError extends Error {
  readonly currentSha256: string;
  readonly currentMtimeMs: number;
  readonly hasBaseVersion: boolean;
  readonly conflictMarkdown?: string;

  constructor(options: {
    message: string;
    currentSha256: string;
    currentMtimeMs: number;
    hasBaseVersion: boolean;
    conflictMarkdown?: string;
  }) {
    super(options.message);
    this.name = "VaultConflictError";
    this.currentSha256 = options.currentSha256;
    this.currentMtimeMs = options.currentMtimeMs;
    this.hasBaseVersion = options.hasBaseVersion;
    this.conflictMarkdown = options.conflictMarkdown;
  }
}

export class VaultNotFoundError extends Error {
  constructor(message: string) {
    super(message);
    this.name = "VaultNotFoundError";
  }
}

const MIME_BY_EXT: Record<string, string> = {
  md: "text/markdown; charset=utf-8",
  markdown: "text/markdown; charset=utf-8",
  txt: "text/plain; charset=utf-8",
  json: "application/json; charset=utf-8",
  yaml: "application/yaml; charset=utf-8",
  yml: "application/yaml; charset=utf-8",
  csv: "text/csv; charset=utf-8",
  png: "image/png",
  jpg: "image/jpeg",
  jpeg: "image/jpeg",
  gif: "image/gif",
  webp: "image/webp",
  svg: "image/svg+xml",
  pdf: "application/pdf",
  mp3: "audio/mpeg",
  m4a: "audio/mp4",
  ogg: "audio/ogg",
  wav: "audio/wav",
  webm: "audio/webm",
};

export function inferMimeType(filePath: string, provided?: string | null): string {
  if (provided && provided.trim()) {
    const clean = provided.trim();
    if (clean !== "application/octet-stream") return clean;
  }
  const dot = filePath.lastIndexOf(".");
  if (dot !== -1) {
    const ext = filePath.slice(dot + 1).toLowerCase();
    const mapped = MIME_BY_EXT[ext];
    if (mapped) return mapped;
  }
  return provided?.trim() || "application/octet-stream";
}

export function isMarkdownPath(filePath: string): boolean {
  const lower = filePath.toLowerCase();
  return lower.endsWith(".md") || lower.endsWith(".markdown");
}

export function normalizeVaultPath(rawPath: string): string {
  let decoded = rawPath;
  try {
    decoded = decodeURIComponent(rawPath);
  } catch {
    throw new VaultPathError("Invalid URL encoding in vault path");
  }

  const trimmed = decoded.trim();
  if (!trimmed) throw new VaultPathError("Vault path cannot be empty");
  if (trimmed.includes("\0")) throw new VaultPathError("Vault path cannot contain null bytes");
  if (trimmed.startsWith("/") || trimmed.includes("\\")) {
    throw new VaultPathError("Vault path must be relative using forward slashes");
  }

  const segments = trimmed.split("/");
  const cleanSegments: string[] = [];
  for (const seg of segments) {
    if (!seg || seg === ".") {
      throw new VaultPathError("Vault path cannot contain empty or '.' segments");
    }
    if (seg === "..") {
      throw new VaultPathError("Vault path cannot contain '..' segments");
    }
    cleanSegments.push(seg);
  }

  const normalized = cleanSegments.join("/");
  if (normalized === ".versions" || normalized.startsWith(".versions/")) {
    throw new VaultPathError("Path prefix '.versions/' is reserved");
  }
  return normalized;
}

export interface PutFileInput {
  path: string;
  body: Uint8Array | string;
  mimeType?: string | null;
  mtimeMs?: number;
  expectedBaseSha256?: string | null;
  autoMerge?: boolean;
  actor: string;
  ctx?: ExecutionContext;
}

export interface PutFileResult {
  path: string;
  sha256: string;
  size: number;
  mimeType: string;
  mtimeMs: number;
  seq: number;
  merged: boolean;
  unchanged: boolean;
}

export class VaultService {
  constructor(private readonly env: Env) {}

  private r2LiveKey(vaultPath: string): string {
    return `vault/${vaultPath}`;
  }

  private r2VersionKey(sha256: string): string {
    return `.versions/${sha256}`;
  }

  private async listAllLivePaths(): Promise<string[]> {
    const result = await this.env.DB.prepare(
      `SELECT path FROM files WHERE deleted = 0`,
    ).all<{ path: string }>();
    return result.results.map((r) => r.path);
  }

  private async indexMarkdownRows(
    vaultPath: string,
    markdownText: string,
    allLivePaths: string[],
  ): Promise<D1PreparedStatement[]> {
    const parsed = parseMarkdownNote(vaultPath, markdownText);
    const pathsWithSelf = allLivePaths.includes(vaultPath)
      ? allLivePaths
      : [...allLivePaths, vaultPath];
    const index = buildKnownPathsIndex(pathsWithSelf);

    const statements: D1PreparedStatement[] = [
      this.env.DB.prepare(`DELETE FROM note_links WHERE source_path = ?`).bind(vaultPath),
      this.env.DB.prepare(`DELETE FROM note_tags WHERE path = ?`).bind(vaultPath),
      this.env.DB.prepare(`DELETE FROM notes_fts WHERE path = ?`).bind(vaultPath),
      this.env.DB.prepare(
        `INSERT INTO notes_meta (
          path, title, basename, aliases_json, frontmatter_json, headings_json,
          tasks_json, word_count, chunk_count, embedded_sha256, embedding_status, embedding_error
        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, COALESCE((SELECT chunk_count FROM notes_meta WHERE path = ?), 0),
          (SELECT embedded_sha256 FROM notes_meta WHERE path = ?), 'pending', NULL)
        ON CONFLICT(path) DO UPDATE SET
          title = excluded.title,
          basename = excluded.basename,
          aliases_json = excluded.aliases_json,
          frontmatter_json = excluded.frontmatter_json,
          headings_json = excluded.headings_json,
          tasks_json = excluded.tasks_json,
          word_count = excluded.word_count,
          embedding_status = 'pending',
          embedding_error = NULL`,
      ).bind(
        vaultPath,
        parsed.title,
        parsed.basename,
        JSON.stringify(parsed.aliases),
        JSON.stringify(parsed.frontmatter),
        JSON.stringify(parsed.headings),
        JSON.stringify(parsed.tasks),
        parsed.wordCount,
        vaultPath,
        vaultPath,
      ),
      this.env.DB.prepare(
        `INSERT INTO notes_fts (path, title, aliases, headings, tags, body)
         VALUES (?, ?, ?, ?, ?, ?)`,
      ).bind(
        vaultPath,
        parsed.title,
        parsed.aliases.join(" "),
        parsed.headings.map((h) => h.text).join(" "),
        parsed.tags.join(" "),
        parsed.body,
      ),
    ];

    for (const tag of parsed.tags) {
      statements.push(
        this.env.DB.prepare(
          `INSERT OR IGNORE INTO note_tags (path, tag) VALUES (?, ?)`,
        ).bind(vaultPath, tag),
      );
    }

    for (const link of parsed.links) {
      const targetPath = resolveWikiLinkTarget(link.targetRaw, vaultPath, index);
      statements.push(
        this.env.DB.prepare(
          `INSERT INTO note_links (
            source_path, target_raw, target_path, heading, alias, is_embed, line_number, snippet
          ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)`,
        ).bind(
          vaultPath,
          link.targetRaw,
          targetPath,
          link.heading,
          link.alias,
          link.isEmbed ? 1 : 0,
          link.lineNumber,
          link.snippet,
        ),
      );
    }

    // Backfill previously unresolved incoming links that now match this note's path or basename
    const lowerPath = vaultPath.toLowerCase();
    const lowerNoExt = stripMdExtension(vaultPath).toLowerCase();
    const lowerBase = parsed.basename.toLowerCase();
    statements.push(
      this.env.DB.prepare(
        `UPDATE note_links
         SET target_path = ?
         WHERE target_path IS NULL
           AND (LOWER(target_raw) = ? OR LOWER(target_raw) = ? OR LOWER(target_raw) = ?)`,
      ).bind(vaultPath, lowerPath, lowerNoExt, lowerBase),
    );

    return statements;
  }

  async putFile(input: PutFileInput): Promise<PutFileResult> {
    const vaultPath = normalizeVaultPath(input.path);
    const isMd = isMarkdownPath(vaultPath);
    const mimeType = inferMimeType(vaultPath, input.mimeType);
    const now = Date.now();
    const mtimeMs = input.mtimeMs ?? now;

    const existing = await this.env.DB.prepare(`SELECT * FROM files WHERE path = ?`)
      .bind(vaultPath)
      .first<FileRecord>();

    let payloadBytes =
      typeof input.body === "string" ? new TextEncoder().encode(input.body) : input.body;
    let payloadText =
      typeof input.body === "string"
        ? input.body
        : isMd
          ? new TextDecoder().decode(input.body)
          : "";
    let merged = false;

    const activeExisting = existing && existing.deleted === 0 ? existing : null;

    if (
      input.expectedBaseSha256 &&
      activeExisting &&
      activeExisting.sha256 !== input.expectedBaseSha256
    ) {
      if (isMd && input.autoMerge) {
        const [baseObj, currentObj] = await Promise.all([
          this.env.VAULT_BUCKET.get(this.r2VersionKey(input.expectedBaseSha256)),
          this.env.VAULT_BUCKET.get(this.r2LiveKey(vaultPath)),
        ]);

        if (baseObj && currentObj) {
          const [baseText, currentText] = await Promise.all([
            baseObj.text(),
            currentObj.text(),
          ]);
          const mergeResult = threeWayMergeMarkdown(baseText, payloadText, currentText);
          if (mergeResult.clean) {
            payloadText = mergeResult.merged;
            payloadBytes = new TextEncoder().encode(payloadText);
            merged = true;
          } else {
            throw new VaultConflictError({
              message: `Merge conflict in '${vaultPath}' (${mergeResult.conflictCount} overlapping section(s))`,
              currentSha256: activeExisting.sha256,
              currentMtimeMs: activeExisting.mtime_ms,
              hasBaseVersion: true,
              conflictMarkdown: mergeResult.merged,
            });
          }
        } else {
          throw new VaultConflictError({
            message: `Conflict in '${vaultPath}': base version not available for 3-way merge`,
            currentSha256: activeExisting.sha256,
            currentMtimeMs: activeExisting.mtime_ms,
            hasBaseVersion: Boolean(baseObj),
          });
        }
      } else {
        const baseObj = await this.env.VAULT_BUCKET.head(
          this.r2VersionKey(input.expectedBaseSha256),
        );
        throw new VaultConflictError({
          message: `Conflict in '${vaultPath}': expected base ${input.expectedBaseSha256}, current is ${activeExisting.sha256}`,
          currentSha256: activeExisting.sha256,
          currentMtimeMs: activeExisting.mtime_ms,
          hasBaseVersion: Boolean(baseObj),
        });
      }
    }

    const newSha = await sha256Hex(payloadBytes);
    if (activeExisting && activeExisting.sha256 === newSha && !merged) {
      return {
        path: vaultPath,
        sha256: newSha,
        size: activeExisting.size,
        mimeType: activeExisting.mime_type,
        mtimeMs: activeExisting.mtime_ms,
        seq: activeExisting.last_seq,
        merged: false,
        unchanged: true,
      };
    }

    // Write live Obsidian-compatible object + historical version blob in parallel
    await Promise.all([
      this.env.VAULT_BUCKET.put(this.r2LiveKey(vaultPath), payloadBytes, {
        httpMetadata: { contentType: mimeType },
        customMetadata: {
          sha256: newSha,
          mtimeMs: String(mtimeMs),
        },
      }),
      this.env.VAULT_BUCKET.put(this.r2VersionKey(newSha), payloadBytes, {
        httpMetadata: { contentType: mimeType },
      }),
    ]);

    // Record monotonic sequence change
    const changeInsert = await this.env.DB.prepare(
      `INSERT INTO changes (path, op, old_path, prev_sha256, new_sha256, actor, created_at)
       VALUES (?, 'upsert', NULL, ?, ?, ?, ?)`,
    )
      .bind(vaultPath, activeExisting?.sha256 ?? null, newSha, input.actor, now)
      .run();
    const seq = Number(changeInsert.meta.last_row_id);

    const statements: D1PreparedStatement[] = [
      this.env.DB.prepare(
        `INSERT INTO files (
          path, sha256, size, mime_type, is_markdown, mtime_ms, updated_at, deleted, last_seq
        ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?)
        ON CONFLICT(path) DO UPDATE SET
          sha256 = excluded.sha256,
          size = excluded.size,
          mime_type = excluded.mime_type,
          is_markdown = excluded.is_markdown,
          mtime_ms = excluded.mtime_ms,
          updated_at = excluded.updated_at,
          deleted = 0,
          last_seq = excluded.last_seq`,
      ).bind(vaultPath, newSha, payloadBytes.byteLength, mimeType, isMd ? 1 : 0, mtimeMs, now, seq),
    ];

    if (isMd) {
      const allLivePaths = await this.listAllLivePaths();
      statements.push(...(await this.indexMarkdownRows(vaultPath, payloadText, allLivePaths)));
    }

    await this.env.DB.batch(statements);

    // Strictly asynchronous semantic embedding enrichment (never blocks the write response)
    if (isMd) {
      scheduleEmbeddingJob(this.env, input.ctx, {
        path: vaultPath,
        sha256: newSha,
        op: "upsert",
      });
    }

    return {
      path: vaultPath,
      sha256: newSha,
      size: payloadBytes.byteLength,
      mimeType,
      mtimeMs,
      seq,
      merged,
      unchanged: false,
    };
  }

  async getFile(rawPath: string): Promise<{ record: FileRecord; object: R2ObjectBody } | null> {
    const vaultPath = normalizeVaultPath(rawPath);
    const record = await this.env.DB.prepare(
      `SELECT * FROM files WHERE path = ? AND deleted = 0`,
    )
      .bind(vaultPath)
      .first<FileRecord>();
    if (!record) return null;

    const object = await this.env.VAULT_BUCKET.get(this.r2LiveKey(vaultPath));
    if (!object) return null;
    return { record, object };
  }

  async getVersion(sha256: string): Promise<R2ObjectBody | null> {
    if (!/^[a-f0-9]{64}$/i.test(sha256)) {
      throw new VaultPathError("Invalid SHA-256 version identifier");
    }
    return this.env.VAULT_BUCKET.get(this.r2VersionKey(sha256.toLowerCase()));
  }

  async deleteFile(input: {
    path: string;
    expectedBaseSha256?: string | null;
    actor: string;
    ctx?: ExecutionContext;
  }): Promise<{ path: string; seq: number }> {
    const vaultPath = normalizeVaultPath(input.path);
    const existing = await this.env.DB.prepare(
      `SELECT * FROM files WHERE path = ? AND deleted = 0`,
    )
      .bind(vaultPath)
      .first<FileRecord>();
    if (!existing) {
      throw new VaultNotFoundError(`Note '${vaultPath}' not found`);
    }
    if (input.expectedBaseSha256 && existing.sha256 !== input.expectedBaseSha256) {
      throw new VaultConflictError({
        message: `Conflict deleting '${vaultPath}': expected ${input.expectedBaseSha256}, current is ${existing.sha256}`,
        currentSha256: existing.sha256,
        currentMtimeMs: existing.mtime_ms,
        hasBaseVersion: true,
      });
    }

    const meta = await this.env.DB.prepare(
      `SELECT chunk_count FROM notes_meta WHERE path = ?`,
    )
      .bind(vaultPath)
      .first<{ chunk_count: number }>();

    // Keep `.versions/<sha256>` intact so undo/recovery always works
    await this.env.VAULT_BUCKET.delete(this.r2LiveKey(vaultPath));

    const now = Date.now();
    const changeInsert = await this.env.DB.prepare(
      `INSERT INTO changes (path, op, old_path, prev_sha256, new_sha256, actor, created_at)
       VALUES (?, 'delete', NULL, ?, NULL, ?, ?)`,
    )
      .bind(vaultPath, existing.sha256, input.actor, now)
      .run();
    const seq = Number(changeInsert.meta.last_row_id);

    await this.env.DB.batch([
      this.env.DB.prepare(
        `UPDATE files SET deleted = 1, updated_at = ?, last_seq = ? WHERE path = ?`,
      ).bind(now, seq, vaultPath),
      this.env.DB.prepare(`DELETE FROM notes_meta WHERE path = ?`).bind(vaultPath),
      this.env.DB.prepare(`DELETE FROM note_links WHERE source_path = ?`).bind(vaultPath),
      this.env.DB.prepare(`DELETE FROM note_tags WHERE path = ?`).bind(vaultPath),
      this.env.DB.prepare(`DELETE FROM notes_fts WHERE path = ?`).bind(vaultPath),
      this.env.DB.prepare(
        `UPDATE note_links SET target_path = NULL WHERE target_path = ?`,
      ).bind(vaultPath),
    ]);

    if (existing.is_markdown === 1) {
      scheduleEmbeddingJob(this.env, input.ctx, {
        path: vaultPath,
        sha256: existing.sha256,
        op: "delete",
        previousChunkCount: meta?.chunk_count ?? 0,
      });
    }

    return { path: vaultPath, seq };
  }

  async moveFile(input: {
    fromPath: string;
    toPath: string;
    rewriteLinks?: boolean;
    actor: string;
    ctx?: ExecutionContext;
  }): Promise<{
    fromPath: string;
    toPath: string;
    seq: number;
    updatedBacklinks: Array<{ path: string; rewrittenCount: number; seq: number }>;
  }> {
    const fromPath = normalizeVaultPath(input.fromPath);
    const toPath = normalizeVaultPath(input.toPath);
    if (fromPath === toPath) {
      const current = await this.env.DB.prepare(
        `SELECT last_seq FROM files WHERE path = ? AND deleted = 0`,
      )
        .bind(fromPath)
        .first<{ last_seq: number }>();
      if (!current) throw new VaultNotFoundError(`File '${fromPath}' not found`);
      return { fromPath, toPath, seq: current.last_seq, updatedBacklinks: [] };
    }

    const existing = await this.env.DB.prepare(
      `SELECT * FROM files WHERE path = ? AND deleted = 0`,
    )
      .bind(fromPath)
      .first<FileRecord>();
    if (!existing) {
      throw new VaultNotFoundError(`File '${fromPath}' not found`);
    }

    const destExisting = await this.env.DB.prepare(
      `SELECT * FROM files WHERE path = ? AND deleted = 0`,
    )
      .bind(toPath)
      .first<FileRecord>();
    if (destExisting) {
      throw new VaultConflictError({
        message: `Destination '${toPath}' already exists`,
        currentSha256: destExisting.sha256,
        currentMtimeMs: destExisting.mtime_ms,
        hasBaseVersion: true,
      });
    }

    const sourceObj = await this.env.VAULT_BUCKET.get(this.r2LiveKey(fromPath));
    if (!sourceObj) {
      throw new VaultNotFoundError(`Object for '${fromPath}' missing in R2`);
    }

    const rawBytes = new Uint8Array(await sourceObj.arrayBuffer());
    const textContent = isMarkdownPath(toPath) ? new TextDecoder().decode(rawBytes) : "";
    const mimeType = inferMimeType(toPath, existing.mime_type);
    const now = Date.now();

    // Find all referencing notes BEFORE clearing note_links for fromPath
    const referencingRows =
      input.rewriteLinks !== false && isMarkdownPath(fromPath)
        ? await this.env.DB.prepare(
            `SELECT DISTINCT source_path FROM note_links
             WHERE target_path = ? OR LOWER(target_raw) = ? OR LOWER(target_raw) = ?`,
          )
            .bind(
              fromPath,
              stripMdExtension(fromPath).toLowerCase(),
              getBasenameWithoutMd(fromPath).toLowerCase(),
            )
            .all<{ source_path: string }>()
        : { results: [] as Array<{ source_path: string }> };

    const oldMeta = await this.env.DB.prepare(
      `SELECT chunk_count FROM notes_meta WHERE path = ?`,
    )
      .bind(fromPath)
      .first<{ chunk_count: number }>();

    // Write destination object & remove old live key
    await this.env.VAULT_BUCKET.put(this.r2LiveKey(toPath), rawBytes, {
      httpMetadata: { contentType: mimeType },
      customMetadata: { sha256: existing.sha256, mtimeMs: String(now) },
    });
    await this.env.VAULT_BUCKET.delete(this.r2LiveKey(fromPath));

    const moveInsert = await this.env.DB.prepare(
      `INSERT INTO changes (path, op, old_path, prev_sha256, new_sha256, actor, created_at)
       VALUES (?, 'move', ?, ?, ?, ?, ?)`,
    )
      .bind(toPath, fromPath, existing.sha256, existing.sha256, input.actor, now)
      .run();
    const moveSeq = Number(moveInsert.meta.last_row_id);

    const allLivePaths = (await this.listAllLivePaths())
      .filter((p) => p !== fromPath)
      .concat(toPath);

    const statements: D1PreparedStatement[] = [
      this.env.DB.prepare(
        `UPDATE files SET deleted = 1, updated_at = ?, last_seq = ? WHERE path = ?`,
      ).bind(now, moveSeq, fromPath),
      this.env.DB.prepare(
        `INSERT INTO files (
          path, sha256, size, mime_type, is_markdown, mtime_ms, updated_at, deleted, last_seq
        ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?)
        ON CONFLICT(path) DO UPDATE SET
          sha256 = excluded.sha256,
          size = excluded.size,
          mime_type = excluded.mime_type,
          is_markdown = excluded.is_markdown,
          mtime_ms = excluded.mtime_ms,
          updated_at = excluded.updated_at,
          deleted = 0,
          last_seq = excluded.last_seq`,
      ).bind(
        toPath,
        existing.sha256,
        rawBytes.byteLength,
        mimeType,
        isMarkdownPath(toPath) ? 1 : 0,
        now,
        now,
        moveSeq,
      ),
      this.env.DB.prepare(`DELETE FROM notes_meta WHERE path = ?`).bind(fromPath),
      this.env.DB.prepare(`DELETE FROM note_links WHERE source_path = ?`).bind(fromPath),
      this.env.DB.prepare(`DELETE FROM note_tags WHERE path = ?`).bind(fromPath),
      this.env.DB.prepare(`DELETE FROM notes_fts WHERE path = ?`).bind(fromPath),
      this.env.DB.prepare(`UPDATE note_links SET target_path = ? WHERE target_path = ?`).bind(
        toPath,
        fromPath,
      ),
    ];

    if (isMarkdownPath(toPath)) {
      // Rewrite self-links inside moved note if any
      const selfCheck = rewriteWikiLinksOnMove(textContent, fromPath, toPath);
      let finalContent = textContent;
      if (selfCheck.rewrittenCount > 0) {
        finalContent = selfCheck.content;
        const rewrittenBytes = new TextEncoder().encode(finalContent);
        const newSha = await sha256Hex(rewrittenBytes);
        await Promise.all([
          this.env.VAULT_BUCKET.put(this.r2LiveKey(toPath), rewrittenBytes, {
            httpMetadata: { contentType: mimeType },
            customMetadata: { sha256: newSha, mtimeMs: String(now) },
          }),
          this.env.VAULT_BUCKET.put(this.r2VersionKey(newSha), rewrittenBytes, {
            httpMetadata: { contentType: mimeType },
          }),
        ]);
        statements.push(
          this.env.DB.prepare(`UPDATE files SET sha256 = ?, size = ? WHERE path = ?`).bind(
            newSha,
            rewrittenBytes.byteLength,
            toPath,
          ),
        );
      }
      statements.push(...(await this.indexMarkdownRows(toPath, finalContent, allLivePaths)));
    }

    await this.env.DB.batch(statements);

    // Async vector cleanup + re-index at new path
    if (existing.is_markdown === 1) {
      scheduleEmbeddingJob(this.env, input.ctx, {
        path: fromPath,
        sha256: existing.sha256,
        op: "delete",
        previousChunkCount: oldMeta?.chunk_count ?? 0,
      });
    }
    if (isMarkdownPath(toPath)) {
      const latest = await this.env.DB.prepare(`SELECT sha256 FROM files WHERE path = ?`)
        .bind(toPath)
        .first<{ sha256: string }>();
      if (latest) {
        scheduleEmbeddingJob(this.env, input.ctx, {
          path: toPath,
          sha256: latest.sha256,
          op: "upsert",
        });
      }
    }

    // Rewrite incoming wikilinks in referencing notes atomically
    const updatedBacklinks: Array<{ path: string; rewrittenCount: number; seq: number }> = [];
    for (const ref of referencingRows.results) {
      if (ref.source_path === fromPath || ref.source_path === toPath) continue;
      if (!isMarkdownPath(ref.source_path)) continue;

      const refFile = await this.getFile(ref.source_path);
      if (!refFile) continue;

      const refText = await refFile.object.text();
      const rewritten = rewriteWikiLinksOnMove(refText, fromPath, toPath);
      if (rewritten.rewrittenCount === 0) continue;

      const saved = await this.putFile({
        path: ref.source_path,
        body: rewritten.content,
        expectedBaseSha256: refFile.record.sha256,
        actor: input.actor,
        ctx: input.ctx,
      });
      updatedBacklinks.push({
        path: ref.source_path,
        rewrittenCount: rewritten.rewrittenCount,
        seq: saved.seq,
      });
    }

    return { fromPath, toPath, seq: moveSeq, updatedBacklinks };
  }

  async getChanges(sinceSeq: number, limit = 500): Promise<{
    cursor: number;
    hasMore: boolean;
    changes: ChangeRecord[];
  }> {
    const safeLimit = Math.min(Math.max(limit, 1), 1000);
    const result = await this.env.DB.prepare(
      `SELECT seq, path, op, old_path, prev_sha256, new_sha256, actor, created_at
       FROM changes
       WHERE seq > ?
       ORDER BY seq ASC
       LIMIT ?`,
    )
      .bind(sinceSeq, safeLimit + 1)
      .all<ChangeRecord>();

    const hasMore = result.results.length > safeLimit;
    const changes = hasMore ? result.results.slice(0, safeLimit) : result.results;
    const cursor = changes.length > 0 ? changes[changes.length - 1]!.seq : sinceSeq;
    return { cursor, hasMore, changes };
  }

  async getTree(includeDeleted = false): Promise<{ latestSeq: number; files: FileRecord[] }> {
    const [latest, files] = await Promise.all([
      this.env.DB.prepare(`SELECT COALESCE(MAX(seq), 0) AS latest_seq FROM changes`).first<{
        latest_seq: number;
      }>(),
      this.env.DB.prepare(
        includeDeleted
          ? `SELECT * FROM files ORDER BY path ASC`
          : `SELECT * FROM files WHERE deleted = 0 ORDER BY path ASC`,
      ).all<FileRecord>(),
    ]);
    return {
      latestSeq: latest?.latest_seq ?? 0,
      files: files.results,
    };
  }

  async getRecentChanges(limit = 30, pathFilter?: string): Promise<ChangeRecord[]> {
    const safeLimit = Math.min(Math.max(limit, 1), 200);
    if (pathFilter) {
      const normalized = normalizeVaultPath(pathFilter);
      const res = await this.env.DB.prepare(
        `SELECT * FROM changes WHERE path = ? OR old_path = ? ORDER BY seq DESC LIMIT ?`,
      )
        .bind(normalized, normalized, safeLimit)
        .all<ChangeRecord>();
      return res.results;
    }
    const res = await this.env.DB.prepare(
      `SELECT * FROM changes ORDER BY seq DESC LIMIT ?`,
    )
      .bind(safeLimit)
      .all<ChangeRecord>();
    return res.results;
  }

  async undoChange(input: {
    seq: number;
    actor: string;
    ctx?: ExecutionContext;
  }): Promise<{ action: "restored" | "deleted" | "moved_back"; path: string; seq: number }> {
    const change = await this.env.DB.prepare(`SELECT * FROM changes WHERE seq = ?`)
      .bind(input.seq)
      .first<ChangeRecord>();
    if (!change) {
      throw new VaultNotFoundError(`Change #${input.seq} not found`);
    }

    if (change.op === "move" && change.old_path) {
      const moved = await this.moveFile({
        fromPath: change.path,
        toPath: change.old_path,
        rewriteLinks: true,
        actor: input.actor,
        ctx: input.ctx,
      });
      return { action: "moved_back", path: moved.toPath, seq: moved.seq };
    }

    if (!change.prev_sha256) {
      const deleted = await this.deleteFile({
        path: change.path,
        actor: input.actor,
        ctx: input.ctx,
      });
      return { action: "deleted", path: deleted.path, seq: deleted.seq };
    }

    const blob = await this.getVersion(change.prev_sha256);
    if (!blob) {
      throw new VaultNotFoundError(
        `Historical snapshot ${change.prev_sha256} is missing from .versions/`,
      );
    }
    const bytes = new Uint8Array(await blob.arrayBuffer());
    const saved = await this.putFile({
      path: change.path,
      body: bytes,
      actor: input.actor,
      ctx: input.ctx,
    });
    return { action: "restored", path: saved.path, seq: saved.seq };
  }

  async resolveNotePath(pathOrName: string): Promise<string | null> {
    const trimmed = pathOrName.trim().replace(/^\/+/, "");
    if (!trimmed) return null;

    // Direct normalized path check first
    try {
      const candidate = normalizeVaultPath(trimmed);
      const exact = await this.env.DB.prepare(
        `SELECT path FROM files WHERE LOWER(path) = LOWER(?) AND deleted = 0`,
      )
        .bind(candidate)
        .first<{ path: string }>();
      if (exact) return exact.path;

      if (!isMarkdownPath(candidate)) {
        const withMd = await this.env.DB.prepare(
          `SELECT path FROM files WHERE LOWER(path) = LOWER(?) AND deleted = 0`,
        )
          .bind(`${candidate}.md`)
          .first<{ path: string }>();
        if (withMd) return withMd.path;
      }
    } catch {
      // Fall through to basename resolution for plain note titles
    }

    const allPaths = await this.listAllLivePaths();
    const index = buildKnownPathsIndex(allPaths);
    return resolveWikiLinkTarget(trimmed, "", index);
  }

  async getNoteDetails(pathOrName: string): Promise<{
    path: string;
    sha256: string;
    mtimeMs: number;
    seq: number;
    title: string;
    content: string;
    frontmatter: Record<string, unknown>;
    tags: string[];
    aliases: string[];
    headings: unknown[];
    tasks: unknown[];
    embeddingStatus: string;
    outgoingLinks: Array<{
      targetRaw: string;
      targetPath: string | null;
      heading: string | null;
      alias: string | null;
      isEmbed: boolean;
      lineNumber: number;
      snippet: string;
    }>;
    backlinks: Array<{
      sourcePath: string;
      lineNumber: number;
      snippet: string;
      alias: string | null;
      heading: string | null;
    }>;
  } | null> {
    const resolvedPath = await this.resolveNotePath(pathOrName);
    if (!resolvedPath) return null;

    const fileResult = await this.getFile(resolvedPath);
    if (!fileResult) return null;

    const content = await fileResult.object.text();
    const [meta, tagsRes, outRes, backRes] = await Promise.all([
      this.env.DB.prepare(`SELECT * FROM notes_meta WHERE path = ?`)
        .bind(resolvedPath)
        .first<{
          title: string;
          aliases_json: string;
          frontmatter_json: string;
          headings_json: string;
          tasks_json: string;
          embedding_status: string;
        }>(),
      this.env.DB.prepare(`SELECT tag FROM note_tags WHERE path = ? ORDER BY tag ASC`)
        .bind(resolvedPath)
        .all<{ tag: string }>(),
      this.env.DB.prepare(
        `SELECT target_raw, target_path, heading, alias, is_embed, line_number, snippet
         FROM note_links WHERE source_path = ? ORDER BY line_number ASC`,
      )
        .bind(resolvedPath)
        .all<{
          target_raw: string;
          target_path: string | null;
          heading: string | null;
          alias: string | null;
          is_embed: number;
          line_number: number;
          snippet: string;
        }>(),
      this.env.DB.prepare(
        `SELECT source_path, line_number, snippet, alias, heading
         FROM note_links WHERE target_path = ? ORDER BY source_path ASC, line_number ASC`,
      )
        .bind(resolvedPath)
        .all<{
          source_path: string;
          line_number: number;
          snippet: string;
          alias: string | null;
          heading: string | null;
        }>(),
    ]);

    return {
      path: resolvedPath,
      sha256: fileResult.record.sha256,
      mtimeMs: fileResult.record.mtime_ms,
      seq: fileResult.record.last_seq,
      title: meta?.title ?? getBasenameWithoutMd(resolvedPath),
      content,
      frontmatter: meta ? (JSON.parse(meta.frontmatter_json) as Record<string, unknown>) : {},
      tags: tagsRes.results.map((r) => r.tag),
      aliases: meta ? (JSON.parse(meta.aliases_json) as string[]) : [],
      headings: meta ? (JSON.parse(meta.headings_json) as unknown[]) : [],
      tasks: meta ? (JSON.parse(meta.tasks_json) as unknown[]) : [],
      embeddingStatus: meta?.embedding_status ?? "skipped",
      outgoingLinks: outRes.results.map((l) => ({
        targetRaw: l.target_raw,
        targetPath: l.target_path,
        heading: l.heading,
        alias: l.alias,
        isEmbed: l.is_embed === 1,
        lineNumber: l.line_number,
        snippet: l.snippet,
      })),
      backlinks: backRes.results.map((b) => ({
        sourcePath: b.source_path,
        lineNumber: b.line_number,
        snippet: b.snippet,
        alias: b.alias,
        heading: b.heading,
      })),
    };
  }

  async listNotes(filters: {
    folder?: string;
    tag?: string;
    frontmatterKey?: string;
    frontmatterValue?: string;
    updatedSinceMs?: number;
    limit?: number;
    offset?: number;
    allowedPrefix?: string | null;
  }): Promise<
    Array<{
      path: string;
      title: string;
      sha256: string;
      mtimeMs: number;
      wordCount: number;
      tags: string[];
      frontmatter: Record<string, unknown>;
      embeddingStatus: string;
    }>
  > {
    const clauses: string[] = ["f.deleted = 0", "f.is_markdown = 1"];
    const params: unknown[] = [];

    if (filters.allowedPrefix) {
      clauses.push("f.path LIKE ?");
      params.push(`${filters.allowedPrefix.replace(/^\/+/, "")}%`);
    }
    if (filters.folder) {
      const cleanFolder = filters.folder.replace(/^\/+/, "").replace(/\/+$/, "");
      if (cleanFolder) {
        clauses.push("f.path LIKE ?");
        params.push(`${cleanFolder}/%`);
      }
    }
    if (filters.tag) {
      const cleanTag = filters.tag.replace(/^#+/, "").toLowerCase();
      clauses.push(
        `EXISTS (SELECT 1 FROM note_tags t WHERE t.path = f.path AND (t.tag = ? OR t.tag LIKE ?))`,
      );
      params.push(cleanTag, `${cleanTag}/%`);
    }
    if (filters.updatedSinceMs !== undefined) {
      clauses.push("f.mtime_ms >= ?");
      params.push(filters.updatedSinceMs);
    }

    const fetchLimit = Math.min(Math.max((filters.limit ?? 50) + (filters.offset ?? 0), 1), 500);
    const res = await this.env.DB.prepare(
      `SELECT f.path, f.sha256, f.mtime_ms, m.title, m.word_count, m.frontmatter_json, m.embedding_status
       FROM files f
       LEFT JOIN notes_meta m ON m.path = f.path
       WHERE ${clauses.join(" AND ")}
       ORDER BY f.mtime_ms DESC
       LIMIT ?`,
    )
      .bind(...params, fetchLimit)
      .all<{
        path: string;
        sha256: string;
        mtime_ms: number;
        title: string | null;
        word_count: number | null;
        frontmatter_json: string | null;
        embedding_status: string | null;
      }>();

    const filteredRows = res.results.filter((row) => {
      if (!filters.frontmatterKey) return true;
      if (!row.frontmatter_json) return false;
      const fm = JSON.parse(row.frontmatter_json) as Record<string, unknown>;
      if (!(filters.frontmatterKey in fm)) return false;
      if (filters.frontmatterValue === undefined) return true;
      const val = fm[filters.frontmatterKey];
      if (Array.isArray(val)) {
        return val.some((v) => String(v).toLowerCase() === filters.frontmatterValue!.toLowerCase());
      }
      return String(val).toLowerCase() === filters.frontmatterValue.toLowerCase();
    });

    const offset = Math.max(filters.offset ?? 0, 0);
    const limit = Math.min(Math.max(filters.limit ?? 50, 1), 200);
    const paged = filteredRows.slice(offset, offset + limit);

    const out = [];
    for (const row of paged) {
      const tagsRes = await this.env.DB.prepare(
        `SELECT tag FROM note_tags WHERE path = ? ORDER BY tag ASC`,
      )
        .bind(row.path)
        .all<{ tag: string }>();
      out.push({
        path: row.path,
        title: row.title ?? getBasenameWithoutMd(row.path),
        sha256: row.sha256,
        mtimeMs: row.mtime_ms,
        wordCount: row.word_count ?? 0,
        tags: tagsRes.results.map((t) => t.tag),
        frontmatter: row.frontmatter_json
          ? (JSON.parse(row.frontmatter_json) as Record<string, unknown>)
          : {},
        embeddingStatus: row.embedding_status ?? "skipped",
      });
    }
    return out;
  }

  async exploreGraph(input: {
    mode: "neighbors" | "orphans" | "inbox";
    path?: string;
    depth?: number;
    inboxFolder?: string;
    allowedPrefix?: string | null;
  }): Promise<Record<string, unknown>> {
    if (input.mode === "inbox") {
      const folder = input.inboxFolder ?? "Inbox";
      const notes = await this.listNotes({
        folder,
        limit: 100,
        allowedPrefix: input.allowedPrefix,
      });
      return { mode: "inbox", folder, count: notes.length, notes };
    }

    if (input.mode === "orphans") {
      const prefixClause = input.allowedPrefix ? "AND f.path LIKE ?" : "";
      const params: unknown[] = input.allowedPrefix
        ? [`${input.allowedPrefix.replace(/^\/+/, "")}%`]
        : [];
      const res = await this.env.DB.prepare(
        `SELECT f.path, COALESCE(m.title, f.path) AS title, f.mtime_ms
         FROM files f
         LEFT JOIN notes_meta m ON m.path = f.path
         WHERE f.deleted = 0
           AND f.is_markdown = 1
           ${prefixClause}
           AND NOT EXISTS (SELECT 1 FROM note_links l WHERE l.source_path = f.path AND l.target_path IS NOT NULL AND l.target_path != f.path)
           AND NOT EXISTS (SELECT 1 FROM note_links l WHERE l.target_path = f.path AND l.source_path != f.path)
         ORDER BY f.mtime_ms DESC
         LIMIT 100`,
      )
        .bind(...params)
        .all<{ path: string; title: string; mtime_ms: number }>();
      return { mode: "orphans", count: res.results.length, orphans: res.results };
    }

    // Neighbors mode (1-2 hops)
    if (!input.path) {
      throw new VaultPathError("'path' is required for explore_graph mode='neighbors'");
    }
    const rootPath = await this.resolveNotePath(input.path);
    if (!rootPath) {
      throw new VaultNotFoundError(`Note '${input.path}' not found`);
    }

    const depth = Math.min(Math.max(input.depth ?? 1, 1), 2);
    const visited = new Set<string>([rootPath]);
    let frontier = [rootPath];
    const edges: Array<{ from: string; to: string; heading: string | null; snippet: string }> = [];

    for (let hop = 0; hop < depth; hop++) {
      if (frontier.length === 0) break;
      const placeholders = frontier.map(() => "?").join(",");
      const [outRes, inRes] = await Promise.all([
        this.env.DB.prepare(
          `SELECT source_path, target_path, heading, snippet
           FROM note_links
           WHERE source_path IN (${placeholders}) AND target_path IS NOT NULL AND target_path != source_path`,
        )
          .bind(...frontier)
          .all<{ source_path: string; target_path: string; heading: string | null; snippet: string }>(),
        this.env.DB.prepare(
          `SELECT source_path, target_path, heading, snippet
           FROM note_links
           WHERE target_path IN (${placeholders}) AND source_path != target_path`,
        )
          .bind(...frontier)
          .all<{ source_path: string; target_path: string; heading: string | null; snippet: string }>(),
      ]);

      const nextFrontier: string[] = [];
      for (const e of [...outRes.results, ...inRes.results]) {
        edges.push({ from: e.source_path, to: e.target_path, heading: e.heading, snippet: e.snippet });
        if (!visited.has(e.source_path)) {
          visited.add(e.source_path);
          nextFrontier.push(e.source_path);
        }
        if (!visited.has(e.target_path)) {
          visited.add(e.target_path);
          nextFrontier.push(e.target_path);
        }
      }
      frontier = nextFrontier;
    }

    // Detect unlinked mentions via safe FTS5 phrase match on basename/title
    const rootMeta = await this.env.DB.prepare(
      `SELECT title, basename FROM notes_meta WHERE path = ?`,
    )
      .bind(rootPath)
      .first<{ title: string; basename: string }>();
    const unlinkedMentions: Array<{ path: string; title: string; snippet: string }> = [];
    const term = (rootMeta?.basename ?? getBasenameWithoutMd(rootPath)).trim();
    if (term.length >= 3) {
      const safePhrase = `"${term.replace(/"/g, '""')}"`;
      try {
        const mentionRes = await this.env.DB.prepare(
          `SELECT n.path, n.title, snippet(notes_fts, 5, '[', ']', '…', 20) AS snippet
           FROM notes_fts
           JOIN notes_meta n ON n.path = notes_fts.path
           WHERE notes_fts MATCH ?
             AND n.path != ?
             AND NOT EXISTS (
               SELECT 1 FROM note_links l WHERE l.source_path = n.path AND l.target_path = ?
             )
           LIMIT 20`,
        )
          .bind(safePhrase, rootPath, rootPath)
          .all<{ path: string; title: string; snippet: string }>();
        unlinkedMentions.push(...mentionRes.results);
      } catch {
        // Ignore FTS edge cases on unusual note filenames
      }
    }

    return {
      mode: "neighbors",
      rootPath,
      depth,
      nodes: Array.from(visited),
      edges,
      unlinkedMentions,
    };
  }

  async reindexAll(options: {
    onlyPendingEmbeddings?: boolean;
    ctx?: ExecutionContext;
  }): Promise<{ indexedFiles: number; scheduledEmbeddings: number }> {
    let indexedFiles = 0;
    let scheduledEmbeddings = 0;

    if (options.onlyPendingEmbeddings) {
      const pending = await this.env.DB.prepare(
        `SELECT f.path, f.sha256
         FROM files f
         JOIN notes_meta m ON m.path = f.path
         WHERE f.deleted = 0 AND f.is_markdown = 1 AND m.embedding_status IN ('pending', 'error', 'skipped')`,
      ).all<{ path: string; sha256: string }>();

      for (const row of pending.results) {
        scheduleEmbeddingJob(this.env, options.ctx, {
          path: row.path,
          sha256: row.sha256,
          op: "upsert",
        });
        scheduledEmbeddings++;
      }
      return { indexedFiles: 0, scheduledEmbeddings };
    }

    // Full rebuild from R2 `vault/` prefix (R2 is always canonical)
    const objects: R2Object[] = [];
    let cursor: string | undefined;
    do {
      const page = await this.env.VAULT_BUCKET.list({
        prefix: "vault/",
        cursor,
      });
      objects.push(...page.objects);
      cursor = page.truncated ? page.cursor : undefined;
    } while (cursor);

    const livePaths = objects.map((o) => o.key.slice("vault/".length)).filter(Boolean);
    const now = Date.now();

    await this.env.DB.batch([
      this.env.DB.prepare(`DELETE FROM notes_meta`),
      this.env.DB.prepare(`DELETE FROM note_links`),
      this.env.DB.prepare(`DELETE FROM note_tags`),
      this.env.DB.prepare(`DELETE FROM notes_fts`),
    ]);

    for (const obj of objects) {
      const vaultPath = obj.key.slice("vault/".length);
      if (!vaultPath) continue;
      const body = await this.env.VAULT_BUCKET.get(obj.key);
      if (!body) continue;

      const bytes = new Uint8Array(await body.arrayBuffer());
      const sha = await sha256Hex(bytes);
      const isMd = isMarkdownPath(vaultPath);
      const mimeType = inferMimeType(vaultPath, body.httpMetadata?.contentType);
      const mtimeMs = Number(obj.customMetadata?.mtimeMs) || obj.uploaded.getTime();

      const stmts: D1PreparedStatement[] = [
        this.env.DB.prepare(
          `INSERT INTO files (
            path, sha256, size, mime_type, is_markdown, mtime_ms, updated_at, deleted, last_seq
          ) VALUES (?, ?, ?, ?, ?, ?, ?, 0, COALESCE((SELECT last_seq FROM files WHERE path = ?), 0))
          ON CONFLICT(path) DO UPDATE SET
            sha256 = excluded.sha256,
            size = excluded.size,
            mime_type = excluded.mime_type,
            is_markdown = excluded.is_markdown,
            mtime_ms = excluded.mtime_ms,
            updated_at = excluded.updated_at,
            deleted = 0`,
        ).bind(vaultPath, sha, bytes.byteLength, mimeType, isMd ? 1 : 0, mtimeMs, now, vaultPath),
      ];

      if (isMd) {
        const text = new TextDecoder().decode(bytes);
        stmts.push(...(await this.indexMarkdownRows(vaultPath, text, livePaths)));
        scheduleEmbeddingJob(this.env, options.ctx, {
          path: vaultPath,
          sha256: sha,
          op: "upsert",
        });
        scheduledEmbeddings++;
      }

      await this.env.DB.batch(stmts);
      indexedFiles++;
    }

    return { indexedFiles, scheduledEmbeddings };
  }
}
