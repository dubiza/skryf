import { parse as parseYaml } from "yaml";
import type {
  NoteChunk,
  ParsedHeading,
  ParsedMarkdownNote,
  ParsedTask,
  ParsedWikiLink,
} from "./types";

const FRONTMATTER_REGEX = /^---[ \t]*\r?\n([\s\S]*?)\r?\n---[ \t]*(?:\r?\n|$)/;
const HEADING_REGEX = /^(#{1,6})[ \t]+(.+?)(?:[ \t]+#+)?[ \t]*$/;
const TASK_REGEX = /^[ \t]*(?:[-*+]|\d+\.)[ \t]+\[([ xX])\][ \t]+(.*)$/;
const FENCE_REGEX = /^[ \t]*(`{3,}|~{3,})/;

const MAX_SNIPPET_LENGTH = 180;
const MAX_CHUNK_CHARS = 1200;

export function getBasenameWithoutMd(filePath: string): string {
  const parts = filePath.split("/");
  const fileName = parts[parts.length - 1] ?? filePath;
  return fileName.toLowerCase().endsWith(".md") ? fileName.slice(0, -3) : fileName;
}

export function stripInlineCode(line: string): string {
  let result = "";
  let i = 0;
  while (i < line.length) {
    if (line[i] === "`") {
      let tickCount = 0;
      const start = i;
      while (i < line.length && line[i] === "`") {
        tickCount++;
        i++;
      }
      const closing = "`".repeat(tickCount);
      const closeIndex = line.indexOf(closing, i);
      if (closeIndex !== -1) {
        result += " ".repeat(closeIndex + tickCount - start);
        i = closeIndex + tickCount;
        continue;
      }
      result += line.slice(start, i);
    } else {
      result += line[i] ?? "";
      i++;
    }
  }
  return result;
}

export function splitFrontmatter(content: string): {
  frontmatter: Record<string, unknown>;
  body: string;
  bodyOffset: number;
  rawYaml: string | null;
} {
  // Handle UTF-8 BOM cleanly without altering body offset semantics
  const hasBom = content.startsWith("\uFEFF");
  const text = hasBom ? content.slice(1) : content;
  const match = FRONTMATTER_REGEX.exec(text);
  if (!match) {
    return { frontmatter: {}, body: text, bodyOffset: 0, rawYaml: null };
  }

  const rawYaml = match[1] ?? "";
  let frontmatter: Record<string, unknown> = {};
  try {
    const parsed = parseYaml(rawYaml);
    if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) {
      frontmatter = parsed as Record<string, unknown>;
    }
  } catch {
    // Malformed YAML frontmatter should never break indexing of the note body.
    frontmatter = {};
  }

  const bodyOffset = match[0].length;
  return {
    frontmatter,
    body: text.slice(bodyOffset),
    bodyOffset,
    rawYaml,
  };
}

function normalizeStringList(value: unknown): string[] {
  if (Array.isArray(value)) {
    return value
      .filter((item): item is string => typeof item === "string")
      .map((item) => item.trim())
      .filter(Boolean);
  }
  if (typeof value === "string") {
    return value
      .split(/[,\s]+/)
      .map((item) => item.trim())
      .filter(Boolean);
  }
  return [];
}

function normalizeAliasList(value: unknown): string[] {
  if (Array.isArray(value)) {
    return value
      .filter((item): item is string => typeof item === "string")
      .map((item) => item.trim())
      .filter(Boolean);
  }
  if (typeof value === "string") {
    return value
      .split(",")
      .map((item) => item.trim())
      .filter(Boolean);
  }
  return [];
}

function normalizeTag(raw: string): string | null {
  const trimmed = raw.replace(/^#+/, "").replace(/\/+$/, "").trim().toLowerCase();
  if (!trimmed) return null;
  // Obsidian ignores purely numeric hashtags like #123
  if (/^\d+$/.test(trimmed)) return null;
  return trimmed;
}

function makeSnippet(line: string): string {
  const clean = line.trim().replace(/\s+/g, " ");
  if (clean.length <= MAX_SNIPPET_LENGTH) return clean;
  return `${clean.slice(0, MAX_SNIPPET_LENGTH - 1)}…`;
}

export function extractWikiLinksFromLine(line: string, lineNumber: number): ParsedWikiLink[] {
  const links: ParsedWikiLink[] = [];
  const sanitized = stripInlineCode(line);
  const regex = /(!)?\[\[([^\]\r\n]+?)\]\]/g;
  let match: RegExpExecArray | null;

  while ((match = regex.exec(sanitized)) !== null) {
    const startIndex = match.index;
    // Ignore backslash-escaped \[[link]] or \![[embed]]
    const prevChar = startIndex > 0 ? sanitized[startIndex - 1] : undefined;
    if (prevChar === "\\") continue;
    // Check \ before ![
    if (match[1] === "!" && startIndex > 1 && sanitized[startIndex - 1] === "\\") continue;

    const fullInner = (match[2] ?? "").trim();
    if (!fullInner) continue;

    // Split optional |alias first (supports escaped \| by taking unescaped |)
    let targetAndHeading = fullInner;
    let alias: string | null = null;
    const pipeIndex = fullInner.indexOf("|");
    if (pipeIndex !== -1) {
      targetAndHeading = fullInner.slice(0, pipeIndex).trim();
      const aliasPart = fullInner.slice(pipeIndex + 1).trim();
      alias = aliasPart || null;
    }

    let targetRaw = targetAndHeading;
    let heading: string | null = null;
    const hashIndex = targetAndHeading.indexOf("#");
    if (hashIndex !== -1) {
      targetRaw = targetAndHeading.slice(0, hashIndex).trim();
      const headingPart = targetAndHeading.slice(hashIndex + 1).trim();
      heading = headingPart || null;
    }

    // Preserve raw snippet from original line
    links.push({
      raw: match[0],
      targetRaw,
      heading,
      alias,
      isEmbed: match[1] === "!",
      lineNumber,
      snippet: makeSnippet(line),
    });
  }

  return links;
}

export function extractInlineTagsFromLine(line: string): string[] {
  const sanitized = stripInlineCode(line);
  // Remove markdown URLs and wikilinks so #anchors inside URLs/links are never treated as tags
  const stripped = sanitized
    .replace(/(!)?\[\[[^\]\r\n]+?\]\]/g, " ")
    .replace(/https?:\/\/[^\s)>]+/g, " ");

  const tags: string[] = [];
  const regex = /(?:^|\s)#([\p{L}\p{N}_/-]+)/gu;
  let match: RegExpExecArray | null;
  while ((match = regex.exec(stripped)) !== null) {
    const raw = match[1];
    if (!raw) continue;
    const normalized = normalizeTag(raw);
    if (normalized) tags.push(normalized);
  }
  return tags;
}

export function parseMarkdownNote(filePath: string, content: string): ParsedMarkdownNote {
  const { frontmatter, body, bodyOffset } = splitFrontmatter(content);
  const basename = getBasenameWithoutMd(filePath);

  const tagSet = new Set<string>();
  for (const t of normalizeStringList(frontmatter.tags ?? frontmatter.tag)) {
    const normalized = normalizeTag(t);
    if (normalized) tagSet.add(normalized);
  }

  const aliases = Array.from(
    new Set(normalizeAliasList(frontmatter.aliases ?? frontmatter.alias)),
  );

  const headings: ParsedHeading[] = [];
  const links: ParsedWikiLink[] = [];
  const tasks: ParsedTask[] = [];

  const bodyLinesBefore =
    bodyOffset > 0 ? content.slice(0, bodyOffset).split(/\r?\n/).length - 1 : 0;

  const lines = body.split(/\r?\n/);
  let inFence = false;
  let fenceChar = "";
  let fenceLength = 0;
  let charOffset = bodyOffset;
  let wordCount = 0;

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i] ?? "";
    const lineNumber = bodyLinesBefore + i + 1;
    const nextOffset = charOffset + line.length + 1;

    const fenceMatch = FENCE_REGEX.exec(line);
    if (fenceMatch && fenceMatch[1]) {
      const marker = fenceMatch[1];
      const ch = marker[0] ?? "`";
      if (!inFence) {
        inFence = true;
        fenceChar = ch;
        fenceLength = marker.length;
        charOffset = nextOffset;
        continue;
      } else if (ch === fenceChar && marker.length >= fenceLength) {
        inFence = false;
        fenceChar = "";
        fenceLength = 0;
        charOffset = nextOffset;
        continue;
      }
    }

    if (inFence) {
      charOffset = nextOffset;
      continue;
    }

    // Count words roughly across non-code prose
    const words = line.trim().split(/\s+/).filter(Boolean);
    wordCount += words.length;

    const headingMatch = HEADING_REGEX.exec(line);
    if (headingMatch && headingMatch[1] && headingMatch[2]) {
      const level = headingMatch[1].length;
      const text = headingMatch[2].trim();
      headings.push({ level, text, line: lineNumber, offset: charOffset });
      // Extract wikilinks inside headings, but skip treating heading hashes as tags.
      links.push(...extractWikiLinksFromLine(text, lineNumber));
      charOffset = nextOffset;
      continue;
    }

    const taskMatch = TASK_REGEX.exec(line);
    if (taskMatch && taskMatch[1] !== undefined && taskMatch[2] !== undefined) {
      tasks.push({
        completed: taskMatch[1].toLowerCase() === "x",
        text: taskMatch[2].trim(),
        lineNumber,
      });
    }

    links.push(...extractWikiLinksFromLine(line, lineNumber));
    for (const tag of extractInlineTagsFromLine(line)) {
      tagSet.add(tag);
    }

    charOffset = nextOffset;
  }

  const frontmatterTitle =
    typeof frontmatter.title === "string" && frontmatter.title.trim()
      ? frontmatter.title.trim()
      : null;
  const h1 = headings.find((h) => h.level === 1)?.text ?? null;
  const title = frontmatterTitle ?? h1 ?? basename;

  return {
    path: filePath,
    basename,
    title,
    frontmatter,
    body,
    bodyOffset,
    headings,
    links,
    tags: Array.from(tagSet),
    aliases,
    tasks,
    wordCount,
  };
}

export function chunkNoteForEmbeddings(
  notePath: string,
  parsed: ParsedMarkdownNote,
  content: string,
): NoteChunk[] {
  const { body, bodyOffset } = splitFrontmatter(content);
  const startLineOffset =
    bodyOffset > 0 ? content.slice(0, bodyOffset).split(/\r?\n/).length - 1 : 0;

  const lines = body.split(/\r?\n/);
  const sections: Array<{
    heading: string;
    startLine: number;
    endLine: number;
    lines: string[];
  }> = [];

  const headingStack: Array<{ level: number; text: string }> = [];
  let currentHeading = parsed.title;
  let currentStartLine = startLineOffset + 1;
  let currentLines: string[] = [];
  let inFence = false;
  let fenceChar = "";
  let fenceLength = 0;

  const flushSection = (endLine: number) => {
    const joined = currentLines.join("\n").trim();
    if (!joined) return;
    sections.push({
      heading: currentHeading,
      startLine: currentStartLine,
      endLine: Math.max(currentStartLine, endLine),
      lines: [...currentLines],
    });
  };

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i] ?? "";
    const lineNumber = startLineOffset + i + 1;

    const fenceMatch = FENCE_REGEX.exec(line);
    if (fenceMatch && fenceMatch[1]) {
      const marker = fenceMatch[1];
      const ch = marker[0] ?? "`";
      if (!inFence) {
        inFence = true;
        fenceChar = ch;
        fenceLength = marker.length;
      } else if (ch === fenceChar && marker.length >= fenceLength) {
        inFence = false;
      }
      currentLines.push(line);
      continue;
    }

    if (!inFence) {
      const headingMatch = /^(#{1,3})[ \t]+(.+?)(?:[ \t]+#+)?[ \t]*$/.exec(line);
      if (headingMatch && headingMatch[1] && headingMatch[2]) {
        flushSection(lineNumber - 1);
        const level = headingMatch[1].length;
        const text = headingMatch[2].trim();
        while (headingStack.length > 0 && (headingStack[headingStack.length - 1]?.level ?? 0) >= level) {
          headingStack.pop();
        }
        headingStack.push({ level, text });
        currentHeading = headingStack.map((h) => h.text).join(" > ");
        currentStartLine = lineNumber;
        currentLines = [line];
        continue;
      }
    }

    currentLines.push(line);
  }

  flushSection(startLineOffset + lines.length);

  if (sections.length === 0) {
    const fallback = body.trim();
    if (!fallback) return [];
    sections.push({
      heading: parsed.title,
      startLine: startLineOffset + 1,
      endLine: startLineOffset + lines.length,
      lines: [fallback],
    });
  }

  const chunks: NoteChunk[] = [];
  for (const section of sections) {
    const fullText = section.lines.join("\n").trim();
    if (fullText.length <= MAX_CHUNK_CHARS) {
      chunks.push({
        index: chunks.length,
        heading: section.heading,
        startLine: section.startLine,
        endLine: section.endLine,
        text: fullText,
        embeddingText: `${notePath} | ${section.heading}\n${fullText}`,
      });
      continue;
    }

    // Sub-split long sections on paragraph boundaries while tracking line ranges
    let buffer = "";
    let chunkStart = section.startLine;
    let cursorLine = section.startLine;
    const paragraphs = fullText.split(/\n{2,}/);

    for (let p = 0; p < paragraphs.length; p++) {
      const para = paragraphs[p] ?? "";
      const paraLineCount = para.split("\n").length;
      if (buffer && buffer.length + para.length + 2 > MAX_CHUNK_CHARS) {
        chunks.push({
          index: chunks.length,
          heading: section.heading,
          startLine: chunkStart,
          endLine: Math.max(chunkStart, cursorLine - 1),
          text: buffer,
          embeddingText: `${notePath} | ${section.heading}\n${buffer}`,
        });
        buffer = "";
        chunkStart = cursorLine;
      }
      if (para.length > MAX_CHUNK_CHARS) {
        // Hard-slice oversized single paragraphs/code blocks
        let pos = 0;
        while (pos < para.length) {
          const slice = para.slice(pos, pos + MAX_CHUNK_CHARS);
          chunks.push({
            index: chunks.length,
            heading: section.heading,
            startLine: cursorLine,
            endLine: cursorLine + paraLineCount - 1,
            text: slice,
            embeddingText: `${notePath} | ${section.heading}\n${slice}`,
          });
          pos += MAX_CHUNK_CHARS;
        }
      } else {
        buffer = buffer ? `${buffer}\n\n${para}` : para;
      }
      cursorLine += paraLineCount + 1;
    }

    if (buffer) {
      chunks.push({
        index: chunks.length,
        heading: section.heading,
        startLine: chunkStart,
        endLine: section.endLine,
        text: buffer,
        embeddingText: `${notePath} | ${section.heading}\n${buffer}`,
      });
    }
  }

  return chunks;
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
  return tokens
    .slice(0, 16)
    .map((token, idx, arr) => {
      const escaped = token.replace(/"/g, '""');
      return idx === arr.length - 1 && token.length >= 3 ? `"${escaped}"*` : `"${escaped}"`;
    })
    .join(" ");
}

