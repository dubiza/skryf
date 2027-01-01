import { describe, expect, it } from "vitest";
import suite from "../fixtures/markdown-suite.json";
import {
  appendToSectionOrEnd,
  buildKnownPathsIndex,
  chunkNoteForEmbeddings,
  isPathAllowed,
  parseMarkdownNote,
  resolveWikiLinkTarget,
  rewriteWikiLinksOnMove,
  sanitizeFtsQuery,
  threeWayMergeMarkdown,
  updateFrontmatterContent,
} from "../src/index";

describe("Golden Markdown suite (cross-language parity)", () => {
  for (const tc of suite.parseCases) {
    it(`parse: ${tc.name}`, () => {
      const parsed = parseMarkdownNote(tc.path, tc.content);
      expect(parsed.title).toBe(tc.expected.title);
      expect(parsed.basename).toBe(tc.expected.basename);
      expect(parsed.aliases).toEqual(tc.expected.aliases);
      expect([...parsed.tags].sort()).toEqual(tc.expected.tagsSorted);
      expect(parsed.headings.map((h) => `${h.level}:${h.text}`)).toEqual(tc.expected.headings);
      expect(parsed.tasks).toEqual(tc.expected.tasks);
      expect(
        parsed.links.map((l) => ({
          target: l.targetRaw,
          heading: l.heading,
          alias: l.alias,
          embed: l.isEmbed,
        })),
      ).toEqual(tc.expected.links);
    });
  }

  for (const tc of suite.resolveCases) {
    it(`resolve: ${tc.name}`, () => {
      const index = buildKnownPathsIndex(tc.knownPaths);
      for (const q of tc.queries) {
        expect(resolveWikiLinkTarget(q.targetRaw, q.sourcePath, index)).toBe(q.expected);
      }
    });
  }

  for (const tc of suite.rewriteCases) {
    it(`rewrite: ${tc.name}`, () => {
      const res = rewriteWikiLinksOnMove(tc.content, tc.oldPath, tc.newPath);
      expect(res.rewrittenCount).toBe(tc.expectedRewrittenCount);
      for (const snippet of tc.mustContain) {
        expect(res.content).toContain(snippet);
      }
    });
  }

  for (const tc of suite.frontmatterPatchCases) {
    it(`frontmatter: ${tc.name}`, () => {
      const updated = updateFrontmatterContent(tc.content, tc.patch);
      for (const snippet of tc.mustContain) expect(updated).toContain(snippet);
      for (const snippet of tc.mustNotContain) expect(updated).not.toContain(snippet);
      expect(updated.endsWith(tc.expectedBodySuffix)).toBe(true);
    });
  }

  for (const tc of suite.appendSectionCases) {
    it(`append: ${tc.name}`, () => {
      const out = appendToSectionOrEnd(tc.content, tc.text, tc.heading ?? undefined);
      for (const snippet of tc.mustContain) expect(out).toContain(snippet);
    });
  }

  for (const tc of suite.mergeCases) {
    it(`merge: ${tc.name}`, () => {
      const res = threeWayMergeMarkdown(tc.base, tc.ours, tc.theirs);
      expect(res.clean).toBe(tc.expectedClean);
      expect(res.conflictCount).toBe(tc.expectedConflictCount);
      for (const snippet of tc.mustContain) expect(res.merged).toContain(snippet);
    });
  }

  for (const tc of suite.ftsSanitizeCases) {
    it(`sanitizeFtsQuery: ${tc.query}`, () => {
      expect(sanitizeFtsQuery(tc.query)).toBe(tc.expected);
    });
  }

  it("chunks notes by heading breadcrumbs", () => {
    const md = `# Guide\n\nIntro paragraph.\n\n## Setup\n\nRun pnpm dev.\n\n### Auth\n\nConfigure OWNER_SECRET.`;
    const parsed = parseMarkdownNote("Guide.md", md);
    const chunks = chunkNoteForEmbeddings("Guide.md", parsed, md);
    expect(chunks.length).toBeGreaterThanOrEqual(3);
    expect(chunks[1]?.heading).toBe("Guide > Setup");
    expect(chunks[2]?.heading).toBe("Guide > Setup > Auth");
  });
});

describe("isPathAllowed folder boundary enforcement", () => {
  it("matches exact folder or descendants without matching sibling prefixes", () => {
    expect(isPathAllowed("Inbox/a.md", "Inbox")).toBe(true);
    expect(isPathAllowed("Inbox/a.md", "/Inbox/")).toBe(true);
    expect(isPathAllowed("Inbox", "Inbox")).toBe(true);
    expect(isPathAllowed("Inbox2/secret.md", "Inbox")).toBe(false);
    expect(isPathAllowed("Inbox2/secret.md", "/Inbox/")).toBe(false);
    expect(isPathAllowed("Other/a.md", null)).toBe(true);
    expect(isPathAllowed("Other/a.md", "")).toBe(true);
    expect(isPathAllowed("Other/a.md", "/")).toBe(true);
  });
});
