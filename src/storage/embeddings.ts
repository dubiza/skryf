import { chunkNoteForEmbeddings, parseMarkdownNote } from "../markdown/parser";
import type { EmbeddingJobMessage, Env } from "../types";

export const EMBEDDING_MODEL = "@cf/baai/bge-base-en-v1.5";
export const WHISPER_MODEL = "@cf/openai/whisper-large-v3-turbo";

export async function sha256Hex(data: Uint8Array | string): Promise<string> {
  const bytes = typeof data === "string" ? new TextEncoder().encode(data) : data;
  const copy = new Uint8Array(bytes.byteLength);
  copy.set(bytes);
  const digest = await crypto.subtle.digest("SHA-256", copy);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

export async function makeVectorId(notePath: string, chunkIndex: number): Promise<string> {
  // Deterministic, short ID safe for Vectorize's 64-byte ID limit
  const hash = await sha256Hex(notePath);
  return `${hash.slice(0, 40)}:${chunkIndex}`;
}

async function markEmbeddingSkipped(db: D1Database, notePath: string): Promise<void> {
  await db
    .prepare(
      `UPDATE notes_meta
       SET embedding_status = 'skipped', embedding_error = NULL
       WHERE path = ?`,
    )
    .bind(notePath)
    .run();
}

/**
 * Schedules asynchronous Vectorize embedding work without ever blocking the caller's HTTP response.
 * Uses Cloudflare Queue if EMBEDDING_QUEUE is bound, otherwise ctx.waitUntil(processEmbeddingJob).
 */
export function scheduleEmbeddingJob(
  env: Env,
  ctx: ExecutionContext | undefined,
  job: EmbeddingJobMessage,
): void {
  const runAsync = async () => {
    try {
      if (env.EMBEDDING_QUEUE) {
        await env.EMBEDDING_QUEUE.send(job);
        return;
      }
      if (env.AI && env.VECTORIZE) {
        await processEmbeddingJob(env, job);
        return;
      }
      if (job.op === "upsert") {
        await markEmbeddingSkipped(env.DB, job.path);
      }
    } catch (error) {
      console.error("[skryf:embeddings] failed to schedule job", job.path, error);
    }
  };

  if (ctx) {
    ctx.waitUntil(runAsync());
  } else {
    void runAsync();
  }
}

function extractEmbeddingVectors(aiResponse: unknown): number[][] {
  if (!aiResponse || typeof aiResponse !== "object") return [];
  const data = (aiResponse as { data?: unknown }).data;
  if (!Array.isArray(data)) return [];
  return data.filter((row): row is number[] => Array.isArray(row));
}

/**
 * Executes a single embedding upsert/delete job.
 * Safe to invoke from ctx.waitUntil() OR a Queue consumer handler.
 * Never throws on AI/Vectorize errors during upsert; records status in D1 instead.
 */
export async function processEmbeddingJob(env: Env, job: EmbeddingJobMessage): Promise<void> {
  if (!env.AI || !env.VECTORIZE) {
    if (job.op === "upsert") {
      await markEmbeddingSkipped(env.DB, job.path);
    }
    return;
  }

  try {
    if (job.op === "delete") {
      const count = Math.min(Math.max(job.previousChunkCount ?? 0, 0), 256);
      if (count > 0) {
        const ids = await Promise.all(
          Array.from({ length: count }, (_, idx) => makeVectorId(job.path, idx)),
        );
        await env.VECTORIZE.deleteByIds(ids);
      }
      return;
    }

    // Skip work if this job has already been superseded by a newer revision or deletion
    const fileRow = await env.DB.prepare(
      `SELECT sha256, deleted, is_markdown FROM files WHERE path = ?`,
    )
      .bind(job.path)
      .first<{ sha256: string; deleted: number; is_markdown: number }>();

    if (!fileRow || fileRow.deleted === 1 || fileRow.is_markdown === 0) {
      return;
    }
    if (fileRow.sha256 !== job.sha256) {
      return;
    }

    const metaRow = await env.DB.prepare(
      `SELECT chunk_count FROM notes_meta WHERE path = ?`,
    )
      .bind(job.path)
      .first<{ chunk_count: number }>();
    const previousChunkCount = metaRow?.chunk_count ?? 0;

    const r2Object = await env.VAULT_BUCKET.get(`vault/${job.path}`);
    if (!r2Object) {
      return;
    }
    const content = await r2Object.text();
    const parsed = parseMarkdownNote(job.path, content);
    const chunks = chunkNoteForEmbeddings(job.path, parsed, content);

    if (chunks.length === 0) {
      if (previousChunkCount > 0) {
        const staleIds = await Promise.all(
          Array.from({ length: previousChunkCount }, (_, idx) => makeVectorId(job.path, idx)),
        );
        await env.VECTORIZE.deleteByIds(staleIds);
      }
      await env.DB.prepare(
        `UPDATE notes_meta
         SET chunk_count = 0, embedded_sha256 = ?, embedding_status = 'ready', embedding_error = NULL
         WHERE path = ?`,
      )
        .bind(job.sha256, job.path)
        .run();
      return;
    }

    // Batch embeddings in groups of 32 to respect Workers AI batch limits
    const BATCH_SIZE = 32;
    const vectors: VectorizeVector[] = [];

    for (let start = 0; start < chunks.length; start += BATCH_SIZE) {
      const slice = chunks.slice(start, start + BATCH_SIZE);
      const texts = slice.map((c) => c.embeddingText);
      const aiResult = await env.AI.run(EMBEDDING_MODEL as keyof AiModels, { text: texts } as never);
      const rows = extractEmbeddingVectors(aiResult);
      if (rows.length !== slice.length) {
        throw new Error(
          `Expected ${slice.length} embeddings from ${EMBEDDING_MODEL}, got ${rows.length}`,
        );
      }

      for (let offset = 0; offset < slice.length; offset++) {
        const chunk = slice[offset]!;
        const values = rows[offset]!;
        const id = await makeVectorId(job.path, chunk.index);
        vectors.push({
          id,
          values,
          metadata: {
            path: job.path,
            title: parsed.title,
            heading: chunk.heading,
            startLine: chunk.startLine,
            endLine: chunk.endLine,
            excerpt: chunk.text.slice(0, 320),
          },
        });
      }
    }

    await env.VECTORIZE.upsert(vectors);

    if (previousChunkCount > chunks.length) {
      const staleIds = await Promise.all(
        Array.from(
          { length: previousChunkCount - chunks.length },
          (_, i) => makeVectorId(job.path, chunks.length + i),
        ),
      );
      await env.VECTORIZE.deleteByIds(staleIds);
    }

    await env.DB.prepare(
      `UPDATE notes_meta
       SET chunk_count = ?, embedded_sha256 = ?, embedding_status = 'ready', embedding_error = NULL
       WHERE path = ? AND EXISTS (
         SELECT 1 FROM files WHERE path = ? AND sha256 = ? AND deleted = 0
       )`,
    )
      .bind(chunks.length, job.sha256, job.path, job.path, job.sha256)
      .run();
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    console.error("[skryf:embeddings] job error", job.path, message);
    if (job.op === "upsert") {
      await env.DB.prepare(
        `UPDATE notes_meta
         SET embedding_status = 'error', embedding_error = ?
         WHERE path = ?`,
      )
        .bind(message.slice(0, 500), job.path)
        .run()
        .catch(() => {});
    }
  }
}

export async function embedQueryText(env: Env, query: string): Promise<number[] | null> {
  if (!env.AI || !env.VECTORIZE) return null;
  const aiResult = await env.AI.run(EMBEDDING_MODEL as keyof AiModels, { text: [query] } as never);
  const rows = extractEmbeddingVectors(aiResult);
  return rows[0] ?? null;
}
