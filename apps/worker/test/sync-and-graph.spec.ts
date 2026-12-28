import { env } from "cloudflare:workers";
import { createExecutionContext, waitOnExecutionContext } from "cloudflare:test";
import { describe, expect, it } from "vitest";
import { createPersonalAccessToken } from "../src/auth/pat";
import worker from "../src/index";
import type { Env } from "../src/types";

function getBaseEnv(): Env {
  return env as unknown as Env;
}

function makeMockAiAndVectorize(options?: { gate?: Promise<void>; failAi?: boolean }) {
  const stored = new Map<string, VectorizeVector>();
  const aiCalls: string[][] = [];

  const mockAi = {
    async run(_model: string, input: { text?: string[] }) {
      const texts = input.text ?? [];
      aiCalls.push(texts);
      if (options?.gate) {
        await options.gate;
      }
      if (options?.failAi) {
        throw new Error("Simulated Workers AI outage");
      }
      // Deterministic tiny embeddings keyed by keyword presence
      return {
        data: texts.map((t) => {
          const lower = t.toLowerCase();
          return [
            lower.includes("cloudflare") || lower.includes("edge") ? 0.9 : 0.1,
            lower.includes("watch") || lower.includes("wear") ? 0.9 : 0.1,
            lower.includes("obsidian") || lower.includes("markdown") ? 0.9 : 0.1,
            0.2,
          ];
        }),
      };
    },
  } as unknown as Ai;

  const mockVectorize = {
    async upsert(vectors: VectorizeVector[]) {
      for (const v of vectors) stored.set(v.id, v);
      return { mutationId: "mock-upsert" };
    },
    async deleteByIds(ids: string[]) {
      for (const id of ids) stored.delete(id);
      return { mutationId: "mock-delete" };
    },
    async query(queryVector: number[], opts?: { topK?: number }) {
      const scored = Array.from(stored.values()).map((v) => {
        const vals = Array.isArray(v.values) ? v.values : Array.from(v.values);
        let dot = 0;
        for (let i = 0; i < Math.min(vals.length, queryVector.length); i++) {
          dot += (vals[i] ?? 0) * (queryVector[i] ?? 0);
        }
        return { id: v.id, score: dot, metadata: v.metadata };
      });
      scored.sort((a, b) => b.score - a.score);
      return {
        count: scored.length,
        matches: scored.slice(0, opts?.topK ?? 10),
      };
    },
  } as unknown as VectorizeIndex;

  return { mockAi, mockVectorize, stored, aiCalls };
}

describe("Vault sync, R2 layout, D1 graph, and async Vectorize enrichment", () => {
  it("stores plain Markdown in vault/, snapshots in .versions/, indexes asynchronously, and degrades cleanly", async () => {
    const baseEnv = getBaseEnv();
    const { token } = await createPersonalAccessToken(baseEnv.DB, {
      name: "test-admin",
      scopes: ["vault:admin"],
    });
    let releaseAi!: () => void;
    const aiGate = new Promise<void>((resolve) => {
      releaseAi = resolve;
    });
    const { mockAi, mockVectorize, stored, aiCalls } = makeMockAiAndVectorize({ gate: aiGate });
    const testEnv: Env = { ...baseEnv, AI: mockAi, VECTORIZE: mockVectorize };

    const noteContent = `# Edge Sync\n\nCloudflare R2 keeps plain Obsidian Markdown files.\n\n## Links\nSee [[Roadmap]].\n`;
    const ctx = createExecutionContext();
    const putRes = await worker.fetch(
      new Request("http://localhost:8787/api/sync/file/Notes/Edge%20Sync.md", {
        method: "PUT",
        headers: {
          Authorization: `Bearer ${token}`,
          "Content-Type": "text/markdown",
        },
        body: noteContent,
      }),
      testEnv,
      ctx,
    );
    expect(putRes.status).toBe(200);
    const putJson = (await putRes.json()) as { path: string; sha256: string; seq: number };
    expect(putJson.path).toBe("Notes/Edge Sync.md");

    // Write MUST return while AI.run is still blocked on aiGate (zero Vectorize writes yet)
    expect(stored.size).toBe(0);
    releaseAi();

    // Live R2 object is unmodified plain Markdown under vault/<path>
    const liveObj = await baseEnv.VAULT_BUCKET.get("vault/Notes/Edge Sync.md");
    expect(liveObj).not.toBeNull();
    expect(await liveObj!.text()).toBe(noteContent);

    // Snapshot exists under .versions/<sha256>
    const versionObj = await baseEnv.VAULT_BUCKET.get(`.versions/${putJson.sha256}`);
    expect(versionObj).not.toBeNull();

    // After waitOnExecutionContext completes, Vectorize has the chunks & D1 shows 'ready'
    await waitOnExecutionContext(ctx);
    expect(aiCalls.length).toBeGreaterThanOrEqual(1);
    expect(stored.size).toBeGreaterThanOrEqual(2);

    const metaRow = await baseEnv.DB.prepare(
      `SELECT embedding_status, chunk_count FROM notes_meta WHERE path = ?`,
    )
      .bind("Notes/Edge Sync.md")
      .first<{ embedding_status: string; chunk_count: number }>();
    expect(metaRow?.embedding_status).toBe("ready");
    expect(metaRow?.chunk_count).toBe(stored.size);

    // Hybrid search succeeds (even with FTS5 special characters in query!)
    const searchCtx = createExecutionContext();
    const searchRes = await worker.fetch(
      new Request(
        `http://localhost:8787/api/search?q=${encodeURIComponent("cloudflare: [[edge]]*")}&expandGraph=true`,
        { headers: { Authorization: `Bearer ${token}` } },
      ),
      testEnv,
      searchCtx,
    );
    await waitOnExecutionContext(searchCtx);
    expect(searchRes.status).toBe(200);
    const searchJson = (await searchRes.json()) as {
      modeUsed: string;
      results: Array<{ path: string; sources: string[] }>;
    };
    expect(searchJson.modeUsed).toBe("hybrid");
    expect(searchJson.results[0]?.path).toBe("Notes/Edge Sync.md");

    // Failing AI never blocks writes; marks embedding_status = 'error'
    const failing = makeMockAiAndVectorize({ failAi: true });
    const failEnv: Env = { ...baseEnv, AI: failing.mockAi, VECTORIZE: failing.mockVectorize };
    const failCtx = createExecutionContext();
    const failRes = await worker.fetch(
      new Request("http://localhost:8787/api/sync/file/Notes/Fallback.md", {
        method: "PUT",
        headers: { Authorization: `Bearer ${token}` },
        body: "# Fallback\nStill writes cleanly.\n",
      }),
      failEnv,
      failCtx,
    );
    expect(failRes.status).toBe(200);
    await waitOnExecutionContext(failCtx);
    const failMeta = await baseEnv.DB.prepare(
      `SELECT embedding_status FROM notes_meta WHERE path = ?`,
    )
      .bind("Notes/Fallback.md")
      .first<{ embedding_status: string }>();
    expect(failMeta?.embedding_status).toBe("error");
  });

  it("handles delta sync, 409 conflicts, 3-way auto-merge, move with backlink rewrite, and quick daily capture", async () => {
    const baseEnv = getBaseEnv();
    const { token } = await createPersonalAccessToken(baseEnv.DB, {
      name: "sync-tester",
      scopes: ["vault:write"],
    });
    const headers = { Authorization: `Bearer ${token}`, "Content-Type": "text/markdown" };

    // 1. Create target note and referencing note
    const targetBase = "# Project Alpha\nLine A\n\nLine B\n";
    const c1 = createExecutionContext();
    const r1 = await worker.fetch(
      new Request("http://localhost:8787/api/sync/file/Projects/Alpha.md", {
        method: "PUT",
        headers,
        body: targetBase,
      }),
      baseEnv,
      c1,
    );
    await waitOnExecutionContext(c1);
    const alphaV1 = (await r1.json()) as { sha256: string; seq: number };

    const c2 = createExecutionContext();
    await worker.fetch(
      new Request("http://localhost:8787/api/sync/file/Notes/Index.md", {
        method: "PUT",
        headers,
        body: "# Index\nWorking on [[Alpha]] and [[Projects/Alpha#Plan|Alpha Plan]].\n",
      }),
      baseEnv,
      c2,
    );
    await waitOnExecutionContext(c2);

    // 2. Device 1 edits Line A
    const c3 = createExecutionContext();
    const r3 = await worker.fetch(
      new Request("http://localhost:8787/api/sync/file/Projects/Alpha.md", {
        method: "PUT",
        headers: { ...headers, "X-Base-Sha256": alphaV1.sha256 },
        body: "# Project Alpha\nLine A (laptop)\n\nLine B\n",
      }),
      baseEnv,
      c3,
    );
    await waitOnExecutionContext(c3);
    expect(r3.status).toBe(200);

    // 3. Device 2 (stale base) without ?merge=auto -> 409 Conflict
    const c4 = createExecutionContext();
    const r4 = await worker.fetch(
      new Request("http://localhost:8787/api/sync/file/Projects/Alpha.md", {
        method: "PUT",
        headers: { ...headers, "X-Base-Sha256": alphaV1.sha256 },
        body: "# Project Alpha\nLine A\n\nLine B (phone)\n",
      }),
      baseEnv,
      c4,
    );
    await waitOnExecutionContext(c4);
    expect(r4.status).toBe(409);

    // 4. Device 2 with ?merge=auto -> clean 3-way merge!
    const c5 = createExecutionContext();
    const r5 = await worker.fetch(
      new Request("http://localhost:8787/api/sync/file/Projects/Alpha.md?merge=auto", {
        method: "PUT",
        headers: { ...headers, "X-Base-Sha256": alphaV1.sha256 },
        body: "# Project Alpha\nLine A\n\nLine B (phone)\n",
      }),
      baseEnv,
      c5,
    );
    await waitOnExecutionContext(c5);
    expect(r5.status).toBe(200);
    const mergedMeta = (await r5.json()) as { merged: boolean };
    expect(mergedMeta.merged).toBe(true);

    const getMerged = await worker.fetch(
      new Request("http://localhost:8787/api/sync/file/Projects/Alpha.md", {
        headers: { Authorization: `Bearer ${token}` },
      }),
      baseEnv,
      createExecutionContext(),
    );
    const mergedText = await getMerged.text();
    expect(mergedText).toContain("Line A (laptop)");
    expect(mergedText).toContain("Line B (phone)");

    // 5. Move note and verify vault-wide [[wikilink]] rewriting
    const c6 = createExecutionContext();
    const moveRes = await worker.fetch(
      new Request("http://localhost:8787/api/sync/move", {
        method: "POST",
        headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
        body: JSON.stringify({
          fromPath: "Projects/Alpha.md",
          toPath: "Projects/Alpha Prime.md",
          rewriteLinks: true,
        }),
      }),
      baseEnv,
      c6,
    );
    await waitOnExecutionContext(c6);
    expect(moveRes.status).toBe(200);
    const moveJson = (await moveRes.json()) as {
      updatedBacklinks: Array<{ path: string; rewrittenCount: number }>;
    };
    expect(moveJson.updatedBacklinks[0]?.path).toBe("Notes/Index.md");
    expect(moveJson.updatedBacklinks[0]?.rewrittenCount).toBe(2);

    const indexObj = await baseEnv.VAULT_BUCKET.get("vault/Notes/Index.md");
    const indexText = await indexObj!.text();
    expect(indexText).toContain("[[Alpha Prime]]");
    expect(indexText).toContain("[[Projects/Alpha Prime#Plan|Alpha Plan]]");

    // 6. Quick Daily capture creates Daily/YYYY-MM-DD.md
    const c7 = createExecutionContext();
    const dailyRes = await worker.fetch(
      new Request("http://localhost:8787/api/quick/daily", {
        method: "POST",
        headers: { Authorization: `Bearer ${token}`, "Content-Type": "application/json" },
        body: JSON.stringify({
          text: "Charge Wear OS watch",
          asTask: true,
          date: "2026-12-27",
          heading: "Tasks",
        }),
      }),
      baseEnv,
      c7,
    );
    await waitOnExecutionContext(c7);
    expect(dailyRes.status).toBe(200);

    const dailyObj = await baseEnv.VAULT_BUCKET.get("vault/Daily/2026-12-27.md");
    expect(await dailyObj!.text()).toContain("## Tasks\n\n- [ ] Charge Wear OS watch");

    // 7. Delta feed shows monotonically increasing changes since seq 0
    const changesRes = await worker.fetch(
      new Request("http://localhost:8787/api/sync/changes?since=0", {
        headers: { Authorization: `Bearer ${token}` },
      }),
      baseEnv,
      createExecutionContext(),
    );
    expect(changesRes.status).toBe(200);
    const changesJson = (await changesRes.json()) as {
      cursor: number;
      changes: Array<{ seq: number; op: string }>;
    };
    expect(changesJson.changes.length).toBeGreaterThanOrEqual(5);
    expect(changesJson.cursor).toBe(changesJson.changes[changesJson.changes.length - 1]!.seq);
  });

  it("enforces folder boundary on allowedPrefix tokens for file access and FTS5 search", async () => {
    const baseEnv = getBaseEnv();
    const admin = await createPersonalAccessToken(baseEnv.DB, {
      name: "admin-prefix-test",
      scopes: ["vault:admin"],
    });
    const scoped = await createPersonalAccessToken(baseEnv.DB, {
      name: "inbox-only",
      scopes: ["vault:read", "vault:append"],
      allowedPrefix: "Inbox",
    });

    for (const [notePath, body] of [
      ["Inbox/hello.md", "# Inbox\nShared secretword inside Inbox.\n"],
      ["Inbox2/private.md", "# Sibling\nShared secretword outside Inbox.\n"],
    ] as const) {
      const ctx = createExecutionContext();
      const res = await worker.fetch(
        new Request(`http://localhost:8787/api/sync/file/${notePath}`, {
          method: "PUT",
          headers: { Authorization: `Bearer ${admin.token}`, "Content-Type": "text/markdown" },
          body,
        }),
        baseEnv,
        ctx,
      );
      await waitOnExecutionContext(ctx);
      expect(res.status).toBe(200);
    }

    const forbiddenGet = await worker.fetch(
      new Request("http://localhost:8787/api/sync/file/Inbox2/private.md", {
        headers: { Authorization: `Bearer ${scoped.token}` },
      }),
      baseEnv,
      createExecutionContext(),
    );
    expect(forbiddenGet.status).toBe(403);

    const searchRes = await worker.fetch(
      new Request("http://localhost:8787/api/search?q=secretword&mode=keyword", {
        headers: { Authorization: `Bearer ${scoped.token}` },
      }),
      baseEnv,
      createExecutionContext(),
    );
    expect(searchRes.status).toBe(200);
    const searchJson = (await searchRes.json()) as { results: Array<{ path: string }> };
    expect(searchJson.results.map((r) => r.path)).toEqual(["Inbox/hello.md"]);
  });
});

