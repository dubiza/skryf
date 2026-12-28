import fs from "node:fs/promises";
import path from "node:path";

interface SyncFileState {
  baseSha256: string;
  lastSyncedMtimeMs: number;
}

interface SyncState {
  lastSeq: number;
  files: Record<string, SyncFileState>;
}

interface ChangeEntry {
  seq: number;
  path: string;
  op: "upsert" | "delete" | "move";
  old_path: string | null;
  prev_sha256: string | null;
  new_sha256: string | null;
  actor: string;
  created_at: number;
}

const STATE_FILE = ".skryf-sync.json";

function parseArgs(argv: string[]) {
  const args: Record<string, string | boolean> = {};
  for (let i = 0; i < argv.length; i++) {
    const token = argv[i]!;
    if (!token.startsWith("--")) continue;
    const key = token.slice(2);
    const next = argv[i + 1];
    if (!next || next.startsWith("--")) {
      args[key] = true;
    } else {
      args[key] = next;
      i++;
    }
  }
  return args;
}

function encodeVaultPath(vaultPath: string): string {
  return vaultPath.split("/").map(encodeURIComponent).join("/");
}

function shouldIgnore(relPath: string): boolean {
  const normalized = relPath.replace(/\\/g, "/");
  if (normalized === STATE_FILE) return true;
  if (normalized === ".DS_Store" || normalized.endsWith("/.DS_Store")) return true;
  if (normalized === ".git" || normalized.startsWith(".git/")) return true;
  if (normalized.startsWith("node_modules/")) return true;
  if (normalized.startsWith(".obsidian/workspace")) return true;
  if (normalized.endsWith(".swp") || normalized.endsWith(".tmp")) return true;
  return false;
}

async function sha256Hex(bytes: Uint8Array): Promise<string> {
  const copy = new Uint8Array(bytes.byteLength);
  copy.set(bytes);
  const digest = await crypto.subtle.digest("SHA-256", copy);
  return Array.from(new Uint8Array(digest))
    .map((b) => b.toString(16).padStart(2, "0"))
    .join("");
}

async function readState(vaultDir: string): Promise<SyncState> {
  const statePath = path.join(vaultDir, STATE_FILE);
  try {
    const raw = await fs.readFile(statePath, "utf8");
    const parsed = JSON.parse(raw) as SyncState;
    return {
      lastSeq: typeof parsed.lastSeq === "number" ? parsed.lastSeq : 0,
      files: parsed.files && typeof parsed.files === "object" ? parsed.files : {},
    };
  } catch {
    return { lastSeq: 0, files: {} };
  }
}

async function writeState(vaultDir: string, state: SyncState): Promise<void> {
  const statePath = path.join(vaultDir, STATE_FILE);
  await fs.writeFile(statePath, `${JSON.stringify(state, null, 2)}\n`, "utf8");
}

async function walkVaultFiles(rootDir: string, currentDir = rootDir): Promise<string[]> {
  const entries = await fs.readdir(currentDir, { withFileTypes: true });
  const results: string[] = [];
  for (const entry of entries) {
    const fullPath = path.join(currentDir, entry.name);
    const relPath = path.relative(rootDir, fullPath).replace(/\\/g, "/");
    if (shouldIgnore(relPath)) continue;
    if (entry.isDirectory()) {
      results.push(...(await walkVaultFiles(rootDir, fullPath)));
    } else if (entry.isFile()) {
      results.push(relPath);
    }
  }
  return results;
}

function makeConflictCopyPath(relPath: string): string {
  const stamp = new Date().toISOString().slice(0, 10);
  const ext = path.extname(relPath);
  const base = ext ? relPath.slice(0, -ext.length) : relPath;
  return `${base} (Conflict ${stamp})${ext}`;
}

async function ensureParentDir(filePath: string): Promise<void> {
  await fs.mkdir(path.dirname(filePath), { recursive: true });
}

async function runSync() {
  const args = parseArgs(process.argv.slice(2));
  const baseUrl = String(args.url ?? process.env.SKRYF_URL ?? "").replace(/\/+$/, "");
  const token = String(args.token ?? process.env.SKRYF_TOKEN ?? "");
  const vaultDir = path.resolve(String(args.dir ?? "."));
  const pushOnly = Boolean(args.push);
  const pullOnly = Boolean(args.pull);
  const doPull = !pushOnly;
  const doPush = !pullOnly;

  if (!baseUrl || !token) {
    console.error(
      "Usage: pnpm sync -- --url <https://skryf.example.com> --token <token> --dir <vault-path> [--push | --pull | --sync]",
    );
    process.exit(1);
  }

  const headers = { Authorization: `Bearer ${token}` };
  const state = await readState(vaultDir);
  let pulledCount = 0;
  let pushedCount = 0;
  let conflictCount = 0;

  if (doPull) {
    let hasMore = true;
    while (hasMore) {
      const res = await fetch(`${baseUrl}/api/sync/changes?since=${state.lastSeq}&limit=200`, {
        headers,
      });
      if (!res.ok) {
        throw new Error(`Failed to fetch changes: HTTP ${res.status} ${await res.text()}`);
      }
      const data = (await res.json()) as {
        cursor: number;
        hasMore: boolean;
        changes: ChangeEntry[];
      };

      // Deduplicate by keeping the latest operation per path inside this page
      for (const ch of data.changes) {
        const localPath = path.join(vaultDir, ch.path);
        if (ch.op === "delete") {
          delete state.files[ch.path];
          await fs.rm(localPath, { force: true });
          pulledCount++;
          continue;
        }
        if (ch.op === "move" && ch.old_path) {
          delete state.files[ch.old_path];
          await fs.rm(path.join(vaultDir, ch.old_path), { force: true });
        }

        // Check if local copy matches remote already
        let localSha: string | null = null;
        try {
          const existingBytes = new Uint8Array(await fs.readFile(localPath));
          localSha = await sha256Hex(existingBytes);
        } catch {
          // File doesn't exist locally yet
        }

        if (ch.new_sha256 && localSha === ch.new_sha256) {
          const stat = await fs.stat(localPath);
          state.files[ch.path] = {
            baseSha256: ch.new_sha256,
            lastSyncedMtimeMs: stat.mtimeMs,
          };
          continue;
        }

        const prevBase = state.files[ch.path]?.baseSha256;
        const localModified = Boolean(localSha && prevBase && localSha !== prevBase);
        if (localModified) {
          // Save conflict copy before writing remote update so zero local work is lost
          const conflictPath = path.join(vaultDir, makeConflictCopyPath(ch.path));
          await ensureParentDir(conflictPath);
          await fs.copyFile(localPath, conflictPath);
          conflictCount++;
          console.warn(`[conflict] Saved local edits to ${path.relative(vaultDir, conflictPath)}`);
        }

        const dl = await fetch(`${baseUrl}/api/sync/file/${encodeVaultPath(ch.path)}`, {
          headers,
        });
        if (dl.status === 404) {
          continue;
        }
        if (!dl.ok) {
          throw new Error(`Failed to download ${ch.path}: HTTP ${dl.status}`);
        }
        const bytes = new Uint8Array(await dl.arrayBuffer());
        const sha = dl.headers.get("X-Skryf-Sha256") ?? (await sha256Hex(bytes));
        await ensureParentDir(localPath);
        await fs.writeFile(localPath, bytes);
        const stat = await fs.stat(localPath);
        state.files[ch.path] = { baseSha256: sha, lastSyncedMtimeMs: stat.mtimeMs };
        pulledCount++;
      }

      state.lastSeq = data.cursor;
      hasMore = data.hasMore;
    }
  }

  if (doPush) {
    const localFiles = await walkVaultFiles(vaultDir);
    const seen = new Set(localFiles);

    for (const relPath of localFiles) {
      const fullPath = path.join(vaultDir, relPath);
      const stat = await fs.stat(fullPath);
      const prev = state.files[relPath];
      const bytes = new Uint8Array(await fs.readFile(fullPath));
      const localSha = await sha256Hex(bytes);

      if (prev && prev.baseSha256 === localSha) {
        continue;
      }

      const reqHeaders: Record<string, string> = {
        ...headers,
        "X-Mtime-Ms": String(Math.floor(stat.mtimeMs)),
      };
      if (prev?.baseSha256) {
        reqHeaders["X-Base-Sha256"] = prev.baseSha256;
      }

      const res = await fetch(
        `${baseUrl}/api/sync/file/${encodeVaultPath(relPath)}?merge=auto`,
        {
          method: "PUT",
          headers: reqHeaders,
          body: bytes,
        },
      );

      if (res.status === 409) {
        const conflictBody = (await res.json()) as {
          error: string;
          conflictMarkdown?: string;
        };
        const conflictRel = makeConflictCopyPath(relPath);
        const conflictFull = path.join(vaultDir, conflictRel);
        await ensureParentDir(conflictFull);
        if (conflictBody.conflictMarkdown) {
          await fs.writeFile(conflictFull, conflictBody.conflictMarkdown, "utf8");
        } else {
          await fs.copyFile(fullPath, conflictFull);
        }
        conflictCount++;
        console.warn(`[conflict] ${relPath}: saved ${conflictRel}`);
        continue;
      }

      if (!res.ok) {
        throw new Error(`Failed to push ${relPath}: HTTP ${res.status} ${await res.text()}`);
      }

      const saved = (await res.json()) as { sha256: string; seq: number; merged: boolean };
      if (saved.merged) {
        // Pull merged content back down so local disk matches server
        const mergedRes = await fetch(`${baseUrl}/api/sync/file/${encodeVaultPath(relPath)}`, {
          headers,
        });
        if (mergedRes.ok) {
          const mergedBytes = new Uint8Array(await mergedRes.arrayBuffer());
          await fs.writeFile(fullPath, mergedBytes);
        }
      }
      const nextStat = await fs.stat(fullPath);
      state.files[relPath] = {
        baseSha256: saved.sha256,
        lastSyncedMtimeMs: nextStat.mtimeMs,
      };
      if (saved.seq > state.lastSeq) state.lastSeq = saved.seq;
      pushedCount++;
    }

    // Handle local deletions only when doing full two-way sync or explicit --push
    for (const trackedPath of Object.keys(state.files)) {
      if (seen.has(trackedPath)) continue;
      const prev = state.files[trackedPath];
      const delHeaders: Record<string, string> = { ...headers };
      if (prev?.baseSha256) delHeaders["X-Base-Sha256"] = prev.baseSha256;
      const res = await fetch(`${baseUrl}/api/sync/file/${encodeVaultPath(trackedPath)}`, {
        method: "DELETE",
        headers: delHeaders,
      });
      if (res.ok) {
        const body = (await res.json()) as { seq?: number };
        if (body.seq && body.seq > state.lastSeq) state.lastSeq = body.seq;
        delete state.files[trackedPath];
        pushedCount++;
      } else if (res.status === 404) {
        delete state.files[trackedPath];
      }
    }
  }

  await writeState(vaultDir, state);
  console.log(
    `Sync complete (cursor=${state.lastSeq}): pulled=${pulledCount}, pushed=${pushedCount}, conflicts=${conflictCount}`,
  );
}

runSync().catch((error) => {
  console.error("[skryf-sync] error:", error);
  process.exit(1);
});
