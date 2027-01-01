import { stringify as stringifyYaml } from "yaml";
import { getBasenameWithoutMd, splitFrontmatter, stripInlineCode } from "./parser";

const FENCE_REGEX = /^[ \t]*(`{3,}|~{3,})/;

export function stripMdExtension(filePath: string): string {
  return filePath.toLowerCase().endsWith(".md") ? filePath.slice(0, -3) : filePath;
}

function getDirname(filePath: string): string {
  const idx = filePath.lastIndexOf("/");
  return idx === -1 ? "" : filePath.slice(0, idx);
}

function pathDistance(fromDir: string, candidatePath: string): number {
  const fromParts = fromDir ? fromDir.split("/") : [];
  const toDir = getDirname(candidatePath);
  const toParts = toDir ? toDir.split("/") : [];
  let common = 0;
  while (common < fromParts.length && common < toParts.length && fromParts[common] === toParts[common]) {
    common++;
  }
  return fromParts.length - common + (toParts.length - common);
}

export interface KnownPathsIndex {
  byLowerPath: Map<string, string>;
  byLowerNoExt: Map<string, string>;
  byLowerBasename: Map<string, string[]>;
}

export function buildKnownPathsIndex(paths: Iterable<string>): KnownPathsIndex {
  const byLowerPath = new Map<string, string>();
  const byLowerNoExt = new Map<string, string>();
  const byLowerBasename = new Map<string, string[]>();

  for (const p of paths) {
    byLowerPath.set(p.toLowerCase(), p);
    byLowerNoExt.set(stripMdExtension(p).toLowerCase(), p);
    const base = getBasenameWithoutMd(p).toLowerCase();
    const list = byLowerBasename.get(base);
    if (list) {
      list.push(p);
    } else {
      byLowerBasename.set(base, [p]);
    }
  }

  return { byLowerPath, byLowerNoExt, byLowerBasename };
}

/**
 * Resolves an Obsidian [[wikilink]] target using Obsidian's precedence:
 * 1. Empty target ([[#Heading]]) -> sourcePath
 * 2. Exact path match (with or without .md, case-insensitive)
 * 3. Shortest/closest basename match across vault
 */
export function resolveWikiLinkTarget(
  targetRaw: string,
  sourcePath: string,
  index: KnownPathsIndex,
): string | null {
  const trimmed = targetRaw.trim().replace(/^\/+/, "");
  if (!trimmed) return sourcePath;

  const lower = trimmed.toLowerCase();
  const exact = index.byLowerPath.get(lower);
  if (exact) return exact;

  const noExt = index.byLowerNoExt.get(stripMdExtension(lower));
  if (noExt) return noExt;

  const baseCandidates = index.byLowerBasename.get(getBasenameWithoutMd(lower));
  if (!baseCandidates || baseCandidates.length === 0) return null;
  if (baseCandidates.length === 1) return baseCandidates[0] ?? null;

  // Prefer closest directory, then shortest path, then lexicographical order
  const sourceDir = getDirname(sourcePath);
  return [...baseCandidates].sort((a, b) => {
    const distDiff = pathDistance(sourceDir, a) - pathDistance(sourceDir, b);
    if (distDiff !== 0) return distDiff;
    const lenDiff = a.length - b.length;
    if (lenDiff !== 0) return lenDiff;
    return a.localeCompare(b);
  })[0] ?? null;
}

/**
 * Rewrites Obsidian [[wikilinks]] and ![[embeds]] targeting `oldPath` to point to `newPath`,
 * preserving #Heading anchors, |Alias display text, and ignoring code fences & inline code spans.
 */
export function rewriteWikiLinksOnMove(
  markdownContent: string,
  oldPath: string,
  newPath: string,
): { content: string; rewrittenCount: number } {
  const oldNoExt = stripMdExtension(oldPath);
  const newNoExt = stripMdExtension(newPath);
  const oldBase = getBasenameWithoutMd(oldPath);
  const newBase = getBasenameWithoutMd(newPath);
  const oldLowerPath = oldPath.toLowerCase();
  const oldLowerNoExt = oldNoExt.toLowerCase();
  const oldLowerBase = oldBase.toLowerCase();
  const newIsMarkdown = newPath.toLowerCase().endsWith(".md");
  const isSameBasename = oldLowerBase === newBase.toLowerCase();

  const lines = markdownContent.split(/\r?\n/);
  const newline = markdownContent.includes("\r\n") ? "\r\n" : "\n";
  let inFence = false;
  let fenceChar = "";
  let fenceLength = 0;
  let rewrittenCount = 0;

  const updatedLines = lines.map((line) => {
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
      return line;
    }

    if (inFence) return line;

    // Mask inline code spans so replacements only operate on real wikilinks
    const masked = stripInlineCode(line);
    const regex = /(!)?\[\[([^\]\r\n]+?)\]\]/g;
    const replacements: Array<{ start: number; end: number; value: string }> = [];
    let match: RegExpExecArray | null;

    while ((match = regex.exec(masked)) !== null) {
      const start = match.index;
      if (start > 0 && masked[start - 1] === "\\") continue;

      const prefix = match[1] ?? "";
      const inner = match[2] ?? "";
      const pipeIndex = inner.indexOf("|");
      const aliasPart = pipeIndex !== -1 ? inner.slice(pipeIndex) : "";
      const beforePipe = pipeIndex !== -1 ? inner.slice(0, pipeIndex) : inner;

      const hashIndex = beforePipe.indexOf("#");
      const headingPart = hashIndex !== -1 ? beforePipe.slice(hashIndex) : "";
      const rawTarget = (hashIndex !== -1 ? beforePipe.slice(0, hashIndex) : beforePipe).trim();
      if (!rawTarget) continue;

      const normalizedTarget = rawTarget.replace(/^\/+/, "");
      const targetLower = normalizedTarget.toLowerCase();
      const targetLowerNoExt = stripMdExtension(targetLower);

      const matchesExactPath =
        targetLower === oldLowerPath || targetLowerNoExt === oldLowerNoExt;
      const matchesBasename = !normalizedTarget.includes("/") && targetLowerNoExt === oldLowerBase;

      if (!matchesExactPath && !matchesBasename) continue;

      let nextTarget: string;
      if (matchesExactPath && normalizedTarget.includes("/")) {
        nextTarget = newIsMarkdown && !targetLower.endsWith(".md") ? newNoExt : newPath;
      } else if (isSameBasename) {
        // Shortest-name link already matches the moved note when basename is unchanged
        continue;
      } else {
        nextTarget = newIsMarkdown ? newBase : newPath;
      }

      const nextValue = `${prefix}[[${nextTarget}${headingPart}${aliasPart}]]`;
      if (nextValue !== line.slice(start, start + match[0].length)) {
        replacements.push({
          start,
          end: start + match[0].length,
          value: nextValue,
        });
      }
    }

    if (replacements.length === 0) return line;
    let rebuilt = line;
    for (let r = replacements.length - 1; r >= 0; r--) {
      const rep = replacements[r]!;
      rebuilt = rebuilt.slice(0, rep.start) + rep.value + rebuilt.slice(rep.end);
      rewrittenCount++;
    }
    return rebuilt;
  });

  return {
    content: updatedLines.join(newline),
    rewrittenCount,
  };
}

/**
 * Patches YAML frontmatter keys cleanly (null or undefined deletes a key)
 * while preserving the Markdown body byte-for-byte.
 */
export function updateFrontmatterContent(
  markdownContent: string,
  patch: Record<string, unknown>,
): string {
  const hasBom = markdownContent.startsWith("\uFEFF");
  const bom = hasBom ? "\uFEFF" : "";
  const { frontmatter, body } = splitFrontmatter(markdownContent);
  const next: Record<string, unknown> = { ...frontmatter };

  for (const [key, value] of Object.entries(patch)) {
    if (value === undefined || value === null) {
      delete next[key];
    } else {
      next[key] = value;
    }
  }

  if (Object.keys(next).length === 0) {
    return `${bom}${body}`;
  }

  const yamlBlock = stringifyYaml(next, { lineWidth: 0 }).trimEnd();
  const separator = body.startsWith("\n") || body.startsWith("\r\n") ? "" : "\n";
  return `${bom}---\n${yamlBlock}\n---${separator}${body}`;
}

/**
 * Appends text under a specific Markdown heading (creating the heading if absent)
 * or at the end of the file if no heading is specified.
 */
export function appendToSectionOrEnd(
  markdownContent: string,
  textToAppend: string,
  heading?: string,
): string {
  const addition = textToAppend.replace(/\r?\n$/, "");
  if (!addition) return markdownContent;

  const newline = markdownContent.includes("\r\n") ? "\r\n" : "\n";
  if (!heading || !heading.trim()) {
    const trimmedEnd = markdownContent.replace(/\s+$/, "");
    if (!trimmedEnd) return `${addition}${newline}`;
    return `${trimmedEnd}${newline}${addition}${newline}`;
  }

  const cleanHeading = heading.trim().replace(/^#{1,6}\s+/, "").trim();
  const targetLower = cleanHeading.toLowerCase();
  const lines = markdownContent.split(/\r?\n/);

  let inFence = false;
  let fenceChar = "";
  let fenceLength = 0;
  let foundIndex = -1;
  let foundLevel = 0;

  for (let i = 0; i < lines.length; i++) {
    const line = lines[i] ?? "";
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
      continue;
    }
    if (inFence) continue;

    const hMatch = /^(#{1,6})[ \t]+(.+?)(?:[ \t]+#+)?[ \t]*$/.exec(line);
    if (!hMatch || !hMatch[1] || !hMatch[2]) continue;

    const level = hMatch[1].length;
    const text = hMatch[2].trim();

    if (foundIndex === -1) {
      if (text.toLowerCase() === targetLower) {
        foundIndex = i;
        foundLevel = level;
      }
    } else if (level <= foundLevel) {
      // Insert right before the next same-or-higher-level heading (above trailing blank lines)
      let insertAt = i;
      while (insertAt > foundIndex + 1 && (lines[insertAt - 1] ?? "").trim() === "") {
        insertAt--;
      }
      const nextLines = [
        ...lines.slice(0, insertAt),
        addition,
        "",
        ...lines.slice(i),
      ];
      return nextLines.join(newline);
    }
  }

  if (foundIndex !== -1) {
    // Target heading runs to EOF
    const trimmed = [...lines];
    while (trimmed.length > foundIndex + 1 && (trimmed[trimmed.length - 1] ?? "").trim() === "") {
      trimmed.pop();
    }
    trimmed.push(addition);
    return `${trimmed.join(newline)}${newline}`;
  }

  // Heading missing -> create it at the end of the note
  const trimmedEnd = markdownContent.replace(/\s+$/, "");
  if (!trimmedEnd) {
    return `## ${cleanHeading}${newline}${newline}${addition}${newline}`;
  }
  return `${trimmedEnd}${newline}${newline}## ${cleanHeading}${newline}${newline}${addition}${newline}`;
}
