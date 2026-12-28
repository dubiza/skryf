import type { Env } from "../types";
import { embedQueryText } from "./embeddings";

export type SearchMode = "hybrid" | "keyword" | "semantic";

export interface SearchOptions {
  query: string;
  mode?: SearchMode;
  folder?: string;
  tag?: string;
  limit?: number;
  expandGraph?: boolean;
  allowedPrefix?: string | null;
}

export interface SearchResultItem {
  path: string;
  title: string;
  score: number;
  sources: Array<"keyword" | "semantic">;
  snippet: string;
  heading?: string;
  tags: string[];
  frontmatter: Record<string, unknown>;
  graphContext?: {
    outgoingLinks: string[];
    backlinks: string[];
  };
}

/**
 * Safely converts arbitrary user/agent search input into an FTS5 query string.
 * Every token is double-quoted so characters like '-', ':', '*', '[[', 'OR'
 * never trigger SQLite FTS5 syntax errors.
 */
export function sanitizeFtsQuery(rawQuery: string): string | null {
  const tokens = rawQuery
    .match(/[\p{L}\p{N}_]+/gu)
    ?.map((t) => t.trim())
    .filter((t) => t.length > 0);
  if (!tokens || tokens.length === 0) return null;
  // Combine tokens with prefix matching on the last term for nicer interactive recall
  return tokens
    .slice(0, 16)
    .map((token, idx, arr) => {
      const escaped = token.replace(/"/g, '""');
      return idx === arr.length - 1 && token.length >= 3 ? `"${escaped}"*` : `"${escaped}"`;
    })
    .join(" ");
}

const RRF_K = 60;

export async function searchVault(
  env: Env,
  options: SearchOptions,
): Promise<{
  query: string;
  modeUsed: "hybrid" | "keyword" | "semantic";
  semanticAvailable: boolean;
  results: SearchResultItem[];
}> {
  const limit = Math.min(Math.max(options.limit ?? 10, 1), 50);
  const candidateLimit = Math.min(limit * 3, 60);
  const requestedMode = options.mode ?? "hybrid";
  const semanticAvailable = Boolean(env.AI && env.VECTORIZE);

  const cleanFolder = options.folder?.replace(/^\/+/, "").replace(/\/+$/, "") || null;
  const cleanTag = options.tag?.replace(/^#+/, "").toLowerCase() || null;
  const allowedPrefix = options.allowedPrefix?.replace(/^\/+/, "") || null;

  const passesPathFilter = (path: string): boolean => {
    if (allowedPrefix && !path.startsWith(allowedPrefix)) return false;
    if (cleanFolder && !path.startsWith(`${cleanFolder}/`)) return false;
    return true;
  };

  // Run keyword FTS5 search and semantic Vectorize search in parallel
  const ftsTask = async (): Promise<
    Array<{ path: string; title: string; snippet: string }>
  > => {
    if (requestedMode === "semantic" && semanticAvailable) return [];
    const safeMatch = sanitizeFtsQuery(options.query);
    if (!safeMatch) return [];

    const clauses: string[] = ["notes_fts MATCH ?", "f.deleted = 0"];
    const params: unknown[] = [safeMatch];

    if (allowedPrefix) {
      clauses.push("f.path LIKE ?");
      params.push(`${allowedPrefix}%`);
    }
    if (cleanFolder) {
      clauses.push("f.path LIKE ?");
      params.push(`${cleanFolder}/%`);
    }
    if (cleanTag) {
      clauses.push(
        `EXISTS (SELECT 1 FROM note_tags t WHERE t.path = f.path AND (t.tag = ? OR t.tag LIKE ?))`,
      );
      params.push(cleanTag, `${cleanTag}/%`);
    }

    const res = await env.DB.prepare(
      `SELECT notes_fts.path,
              COALESCE(m.title, notes_fts.title) AS title,
              snippet(notes_fts, 5, '[', ']', '…', 24) AS snippet,
              bm25(notes_fts, 5.0, 3.0, 2.0, 2.0, 1.0) AS rank_score
       FROM notes_fts
       JOIN files f ON f.path = notes_fts.path
       LEFT JOIN notes_meta m ON m.path = notes_fts.path
       WHERE ${clauses.join(" AND ")}
       ORDER BY rank_score ASC
       LIMIT ?`,
    )
      .bind(...params, candidateLimit)
      .all<{ path: string; title: string; snippet: string }>();
    return res.results;
  };

  const semanticTask = async (): Promise<
    Array<{ path: string; title: string; snippet: string; heading?: string }>
  > => {
    if (requestedMode === "keyword" || !semanticAvailable) return [];
    try {
      const vector = await embedQueryText(env, options.query);
      if (!vector) return [];
      const matches = await env.VECTORIZE!.query(vector, {
        topK: candidateLimit,
        returnMetadata: "all",
      });

      const deduped: Array<{ path: string; title: string; snippet: string; heading?: string }> = [];
      const seenPaths = new Set<string>();
      for (const m of matches.matches) {
        const meta = m.metadata as Record<string, unknown> | undefined;
        const path = typeof meta?.path === "string" ? meta.path : null;
        if (!path || seenPaths.has(path) || !passesPathFilter(path)) continue;
        seenPaths.add(path);
        deduped.push({
          path,
          title: typeof meta?.title === "string" ? meta.title : path,
          heading: typeof meta?.heading === "string" ? meta.heading : undefined,
          snippet: typeof meta?.excerpt === "string" ? meta.excerpt : "",
        });
      }
      return deduped;
    } catch (error) {
      console.error("[skryf:search] semantic query fallback to keyword:", error);
      return [];
    }
  };

  const [keywordHits, semanticHits] = await Promise.all([ftsTask(), semanticTask()]);

  const modeUsed: "hybrid" | "keyword" | "semantic" =
    requestedMode === "keyword"
      ? "keyword"
      : !semanticAvailable
        ? "keyword"
        : requestedMode === "semantic"
          ? "semantic"
          : semanticHits.length > 0
            ? "hybrid"
            : "keyword";

  // Reciprocal Rank Fusion (RRF)
  const merged = new Map<
    string,
    {
      path: string;
      title: string;
      score: number;
      sources: Set<"keyword" | "semantic">;
      snippet: string;
      heading?: string;
    }
  >();

  keywordHits.forEach((hit, rank) => {
    const entry = merged.get(hit.path) ?? {
      path: hit.path,
      title: hit.title,
      score: 0,
      sources: new Set<"keyword" | "semantic">(),
      snippet: hit.snippet,
    };
    entry.score += 1 / (RRF_K + rank + 1);
    entry.sources.add("keyword");
    if (!entry.snippet && hit.snippet) entry.snippet = hit.snippet;
    merged.set(hit.path, entry);
  });

  semanticHits.forEach((hit, rank) => {
    const entry = merged.get(hit.path) ?? {
      path: hit.path,
      title: hit.title,
      score: 0,
      sources: new Set<"keyword" | "semantic">(),
      snippet: hit.snippet,
      heading: hit.heading,
    };
    entry.score += 1 / (RRF_K + rank + 1);
    entry.sources.add("semantic");
    if (!entry.heading && hit.heading) entry.heading = hit.heading;
    if (!entry.snippet && hit.snippet) entry.snippet = hit.snippet;
    merged.set(hit.path, entry);
  });

  const ranked = Array.from(merged.values())
    .sort((a, b) => b.score - a.score)
    .slice(0, candidateLimit);

  const results: SearchResultItem[] = [];
  for (const item of ranked) {
    if (results.length >= limit) break;

    const [fileExists, metaRow, tagsRes] = await Promise.all([
      env.DB.prepare(`SELECT deleted FROM files WHERE path = ?`)
        .bind(item.path)
        .first<{ deleted: number }>(),
      env.DB.prepare(`SELECT title, frontmatter_json FROM notes_meta WHERE path = ?`)
        .bind(item.path)
        .first<{ title: string; frontmatter_json: string }>(),
      env.DB.prepare(`SELECT tag FROM note_tags WHERE path = ? ORDER BY tag ASC`)
        .bind(item.path)
        .all<{ tag: string }>(),
    ]);

    if (!fileExists || fileExists.deleted === 1) continue;
    const tags = tagsRes.results.map((t) => t.tag);
    if (cleanTag && !tags.some((t) => t === cleanTag || t.startsWith(`${cleanTag}/`))) {
      continue;
    }

    let graphContext: SearchResultItem["graphContext"];
    if (options.expandGraph) {
      const [outRes, inRes] = await Promise.all([
        env.DB.prepare(
          `SELECT DISTINCT target_path FROM note_links
           WHERE source_path = ? AND target_path IS NOT NULL AND target_path != ? LIMIT 15`,
        )
          .bind(item.path, item.path)
          .all<{ target_path: string }>(),
        env.DB.prepare(
          `SELECT DISTINCT source_path FROM note_links
           WHERE target_path = ? AND source_path != ? LIMIT 15`,
        )
          .bind(item.path, item.path)
          .all<{ source_path: string }>(),
      ]);
      graphContext = {
        outgoingLinks: outRes.results.map((r) => r.target_path),
        backlinks: inRes.results.map((r) => r.source_path),
      };
    }

    results.push({
      path: item.path,
      title: metaRow?.title ?? item.title,
      score: Number(item.score.toFixed(6)),
      sources: Array.from(item.sources),
      snippet: item.snippet,
      heading: item.heading,
      tags,
      frontmatter: metaRow ? (JSON.parse(metaRow.frontmatter_json) as Record<string, unknown>) : {},
      graphContext,
    });
  }

  return { query: options.query, modeUsed, semanticAvailable, results };
}
