import { Hono } from "hono";
import { insufficientScope } from "@cloudflare/workers-oauth-provider";
import { appendToSectionOrEnd } from "../markdown/links";
import { WHISPER_MODEL } from "../storage/embeddings";
import { VaultPathError, VaultService } from "../storage/vault-service";
import { hasScope, isPathAllowed } from "../types";
import type { ApiHonoEnv } from "./sync";

function formatDateIso(date = new Date()): string {
  return date.toISOString().slice(0, 10);
}

function formatTimeHHMM(date = new Date()): string {
  return date.toISOString().slice(11, 16);
}

function sanitizeFileName(raw: string): string {
  return raw
    .replace(/[<>:"/\\|?*\x00-\x1f]/g, "-")
    .replace(/\s+/g, " ")
    .trim()
    .slice(0, 80);
}

export function createQuickRouter(): Hono<ApiHonoEnv> {
  const app = new Hono<ApiHonoEnv>();

  app.post("/daily", async (c) => {
    const auth = c.get("oauthAuth");
    const props = c.get("authProps");
    if (!hasScope(auth.scope, "vault:append")) {
      return insufficientScope(auth, ["vault:append"]);
    }

    const payload = (await c.req.json().catch(() => null)) as {
      text?: string;
      asTask?: boolean;
      heading?: string;
      date?: string;
      folder?: string;
      includeTimestamp?: boolean;
    } | null;

    if (!payload?.text || !payload.text.trim()) {
      return c.json({ error: "'text' is required" }, 400);
    }

    const dateStr =
      payload.date && /^\d{4}-\d{2}-\d{2}$/.test(payload.date)
        ? payload.date
        : formatDateIso();
    const folder = (payload.folder ?? "Daily").replace(/^\/+|\/+$/g, "") || "Daily";
    const path = `${folder}/${dateStr}.md`;
    if (!isPathAllowed(path, props.allowedPrefix)) {
      return c.json({ error: "Access denied for Daily Note path" }, 403);
    }

    const bodyText = payload.text.trim();
    const entry = payload.asTask
      ? `- [ ] ${bodyText}`
      : payload.includeTimestamp === false
        ? `- ${bodyText}`
        : `- ${formatTimeHHMM()} ${bodyText}`;

    const vault = new VaultService(c.env);
    try {
      const existing = await vault.getFile(path);
      let nextContent: string;
      let expectedBase: string | null = null;
      if (existing) {
        expectedBase = existing.record.sha256;
        const currentText = await existing.object.text();
        nextContent = appendToSectionOrEnd(currentText, entry, payload.heading);
      } else {
        const starter = `---\ndate: ${dateStr}\ntags:\n  - daily\n---\n\n# ${dateStr}\n`;
        nextContent = appendToSectionOrEnd(starter, entry, payload.heading);
      }

      const saved = await vault.putFile({
        path,
        body: nextContent,
        expectedBaseSha256: expectedBase,
        autoMerge: true,
        actor: props.actor,
        ctx: c.get("execCtx"),
      });
      return c.json({ ...saved, entry });
    } catch (error) {
      if (error instanceof VaultPathError) return c.json({ error: error.message }, 400);
      throw error;
    }
  });

  app.post("/inbox", async (c) => {
    const auth = c.get("oauthAuth");
    const props = c.get("authProps");
    if (!hasScope(auth.scope, "vault:append")) {
      return insufficientScope(auth, ["vault:append"]);
    }

    const payload = (await c.req.json().catch(() => null)) as {
      title?: string;
      text?: string;
      tags?: string[];
    } | null;
    if (!payload?.text || !payload.text.trim()) {
      return c.json({ error: "'text' is required" }, 400);
    }

    const now = new Date();
    const slug = payload.title
      ? sanitizeFileName(payload.title)
      : `Capture ${now.toISOString().replace(/[:.]/g, "-").slice(0, 19)}`;
    const path = `Inbox/${slug || "Capture"}.md`;
    if (!isPathAllowed(path, props.allowedPrefix)) {
      return c.json({ error: "Access denied for Inbox path" }, 403);
    }

    const tags = Array.isArray(payload.tags)
      ? payload.tags.map((t) => String(t).replace(/^#+/, "").trim()).filter(Boolean)
      : ["inbox"];
    const tagYaml = tags.length > 0 ? `tags:\n${tags.map((t) => `  - ${t}`).join("\n")}\n` : "";
    const title = payload.title?.trim() || slug;
    const content = `---\ncreated: ${now.toISOString()}\n${tagYaml}---\n\n# ${title}\n\n${payload.text.trim()}\n`;

    const vault = new VaultService(c.env);
    const saved = await vault.putFile({
      path,
      body: content,
      actor: props.actor,
      ctx: c.get("execCtx"),
    });
    return c.json(saved);
  });

  app.post("/voice", async (c) => {
    const auth = c.get("oauthAuth");
    const props = c.get("authProps");
    if (!hasScope(auth.scope, "vault:append")) {
      return insufficientScope(auth, ["vault:append"]);
    }
    if (!c.env.AI) {
      return c.json(
        { error: "Workers AI binding (AI) is not configured on this deployment." },
        501,
      );
    }

    let audioBytes: Uint8Array;
    const contentType = c.req.header("Content-Type") ?? "";
    if (contentType.includes("multipart/form-data")) {
      const form = await c.req.formData();
      const file = form.get("audio") ?? form.get("file");
      if (!file || !(file instanceof File)) {
        return c.json({ error: "Missing 'audio' file field" }, 400);
      }
      audioBytes = new Uint8Array(await file.arrayBuffer());
    } else {
      audioBytes = new Uint8Array(await c.req.arrayBuffer());
    }

    if (audioBytes.byteLength === 0) {
      return c.json({ error: "Audio payload is empty" }, 400);
    }

    const aiResult = (await c.env.AI.run(
      WHISPER_MODEL as keyof AiModels,
      { audio: [...audioBytes] } as never,
    )) as { text?: string };
    const transcript = (aiResult?.text ?? "").trim();
    if (!transcript) {
      return c.json({ error: "Transcription returned empty text" }, 422);
    }

    const target = c.req.query("target") === "inbox" ? "inbox" : "daily";
    const vault = new VaultService(c.env);
    if (target === "inbox") {
      const now = new Date();
      const path = `Inbox/Voice ${now.toISOString().replace(/[:.]/g, "-").slice(0, 19)}.md`;
      if (!isPathAllowed(path, props.allowedPrefix)) {
        return c.json({ error: "Access denied for Inbox path" }, 403);
      }
      const content = `---\ncreated: ${now.toISOString()}\ntags:\n  - inbox\n  - voice\n---\n\n${transcript}\n`;
      const saved = await vault.putFile({
        path,
        body: content,
        actor: props.actor,
        ctx: c.get("execCtx"),
      });
      return c.json({ ...saved, transcript });
    }

    const dateStr = formatDateIso();
    const path = `Daily/${dateStr}.md`;
    if (!isPathAllowed(path, props.allowedPrefix)) {
      return c.json({ error: "Access denied for Daily Note path" }, 403);
    }
    const entry = `- ${formatTimeHHMM()} [voice] ${transcript}`;
    const existing = await vault.getFile(path);
    const nextContent = existing
      ? appendToSectionOrEnd(await existing.object.text(), entry, "Voice Notes")
      : appendToSectionOrEnd(
          `---\ndate: ${dateStr}\ntags:\n  - daily\n---\n\n# ${dateStr}\n`,
          entry,
          "Voice Notes",
        );

    const saved = await vault.putFile({
      path,
      body: nextContent,
      expectedBaseSha256: existing?.record.sha256 ?? null,
      autoMerge: true,
      actor: props.actor,
      ctx: c.get("execCtx"),
    });
    return c.json({ ...saved, transcript });
  });

  return app;
}
