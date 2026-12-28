import { describe, expect, it } from "vitest";
import {
  appendToSectionOrEnd,
  buildKnownPathsIndex,
  resolveWikiLinkTarget,
  rewriteWikiLinksOnMove,
  updateFrontmatterContent,
} from "../src/markdown/links";
import { threeWayMergeMarkdown } from "../src/markdown/merge";
import { chunkNoteForEmbeddings, parseMarkdownNote } from "../src/markdown/parser";

describe("Markdown parser (Obsidian compatibility)", () => {
  it("extracts frontmatter, headings, wikilinks, embeds, tags, and tasks while ignoring code blocks", () => {
    const md = `---
title: Architecture Overview
tags:
  - project/skryf
  - Sync
aliases:
  - Skryf Arch
---

# Architecture Overview

See [[Projects/Sync Engine#Delta Feed|the sync feed]] and [[Daily/2026-12-27]].
Also embed ![[Attachments/diagram.png]] and jump to [[#Details]].
Inline code \`[[FakeLink]] #faketag\` and escaped \\[[NotALink]] should be ignored.
Numeric #123 and URL https://example.com/page#anchor are not tags.
Real inline tag: #notes/obsidian and #architecture.

\`\`\`md
[[CodeBlockLink]]
#codeblocktag
- [ ] Fake task in code
\`\`\`

## Details

- [x] Design R2 layout
- [ ] Build Wear OS companion
`;

    const parsed = parseMarkdownNote("Docs/Architecture.md", md);

    expect(parsed.title).toBe("Architecture Overview");
    expect(parsed.basename).toBe("Architecture");
    expect(parsed.aliases).toEqual(["Skryf Arch"]);
    expect(parsed.tags.sort()).toEqual(["architecture", "notes/obsidian", "project/skryf", "sync"]);
    expect(parsed.headings.map((h) => `${h.level}:${h.text}`)).toEqual([
      "1:Architecture Overview",
      "2:Details",
    ]);
    expect(parsed.tasks).toEqual([
      { text: "Design R2 layout", completed: true, lineNumber: 26 },
      { text: "Build Wear OS companion", completed: false, lineNumber: 27 },
    ]);

    const targets = parsed.links.map((l) => ({
      target: l.targetRaw,
      heading: l.heading,
      alias: l.alias,
      embed: l.isEmbed,
    }));
    expect(targets).toEqual([
      { target: "Projects/Sync Engine", heading: "Delta Feed", alias: "the sync feed", embed: false },
      { target: "Daily/2026-12-27", heading: null, alias: null, embed: false },
      { target: "Attachments/diagram.png", heading: null, alias: null, embed: true },
      { target: "", heading: "Details", alias: null, embed: false },
    ]);
  });

  it("chunks notes by heading breadcrumbs", () => {
    const md = `# Guide\n\nIntro paragraph.\n\n## Setup\n\nRun pnpm dev.\n\n### Auth\n\nConfigure OWNER_SECRET.`;
    const parsed = parseMarkdownNote("Guide.md", md);
    const chunks = chunkNoteForEmbeddings("Guide.md", parsed, md);
    expect(chunks.length).toBeGreaterThanOrEqual(3);
    expect(chunks[1]?.heading).toBe("Guide > Setup");
    expect(chunks[2]?.heading).toBe("Guide > Setup > Auth");
  });
});

describe("Obsidian link resolution, rewriting, frontmatter, and section append", () => {
  it("resolves exact path, case-insensitive no-ext path, and closest basename", () => {
    const index = buildKnownPathsIndex([
      "Notes/Alpha.md",
      "Archive/Alpha.md",
      "Projects/Roadmap.md",
      "Attachments/shot.png",
    ]);

    expect(resolveWikiLinkTarget("", "Projects/Roadmap.md", index)).toBe("Projects/Roadmap.md");
    expect(resolveWikiLinkTarget("projects/roadmap", "Notes/Alpha.md", index)).toBe("Projects/Roadmap.md");
    expect(resolveWikiLinkTarget("Alpha", "Archive/Sub/Item.md", index)).toBe("Archive/Alpha.md");
    expect(resolveWikiLinkTarget("Alpha", "Notes/Beta.md", index)).toBe("Notes/Alpha.md");
    expect(resolveWikiLinkTarget("shot.png", "Notes/Beta.md", index)).toBe("Attachments/shot.png");
    expect(resolveWikiLinkTarget("Missing Note", "Notes/Beta.md", index)).toBeNull();
  });

  it("rewrites wikilinks on rename while preserving heading, alias, and ignoring code", () => {
    const input = `Check [[Alpha]], [[Alpha#Plan|the plan]], [[Projects/Alpha#Spec]], and ![[Alpha]].
Ignore \`[[Alpha]]\`.
\`\`\`
[[Alpha]]
\`\`\`
`;
    const res = rewriteWikiLinksOnMove(input, "Projects/Alpha.md", "Projects/Alpha v2.md");
    expect(res.rewrittenCount).toBe(4);
    expect(res.content).toContain("[[Alpha v2]]");
    expect(res.content).toContain("[[Alpha v2#Plan|the plan]]");
    expect(res.content).toContain("[[Projects/Alpha v2#Spec]]");
    expect(res.content).toContain("![[Alpha v2]]");
    expect(res.content).toContain("`[[Alpha]]`");
    expect(res.content).toContain("```\n[[Alpha]]\n```");
  });

  it("patches YAML frontmatter without altering body prose", () => {
    const md = `---\nstatus: draft\ntags:\n  - a\n---\n\n# Note\n\nExact   body\nlines.\n`;
    const updated = updateFrontmatterContent(md, { status: "active", owner: "dubiza", tags: null });
    expect(updated).toContain("status: active");
    expect(updated).toContain("owner: dubiza");
    expect(updated).not.toContain("tags:");
    expect(updated.endsWith("\n# Note\n\nExact   body\nlines.\n")).toBe(true);
  });

  it("appends under an existing heading or creates a missing heading", () => {
    const md = `# Daily\n\n## Tasks\n- [ ] Existing\n\n## Notes\nHello\n`;
    const underExisting = appendToSectionOrEnd(md, "- [ ] From watch", "Tasks");
    expect(underExisting).toContain("- [ ] Existing\n- [ ] From watch\n\n## Notes");

    const missingHeading = appendToSectionOrEnd(md, "- Voice memo", "Voice Notes");
    expect(missingHeading).toContain("## Voice Notes\n\n- Voice memo");
  });
});

describe("3-way Markdown line merge", () => {
  it("auto-merges non-overlapping edits cleanly", () => {
    const base = "# Daily\n\n## Top\nline 1\n\n## Bottom\nline 2\n";
    const ours = "# Daily\n\n## Top\nline 1 edited on laptop\n\n## Bottom\nline 2\n";
    const theirs = "# Daily\n\n## Top\nline 1\n\n## Bottom\nline 2\n- Added from watch\n";
    const res = threeWayMergeMarkdown(base, ours, theirs);
    expect(res.clean).toBe(true);
    expect(res.conflictCount).toBe(0);
    expect(res.merged).toContain("line 1 edited on laptop");
    expect(res.merged).toContain("- Added from watch");
  });

  it("flags overlapping edits to the same line with conflict markers", () => {
    const base = "# Note\nshared line\n";
    const ours = "# Note\ndesktop version\n";
    const theirs = "# Note\nphone version\n";
    const res = threeWayMergeMarkdown(base, ours, theirs);
    expect(res.clean).toBe(false);
    expect(res.conflictCount).toBe(1);
    expect(res.merged).toContain("<<<<<<< local");
    expect(res.merged).toContain("desktop version");
    expect(res.merged).toContain("phone version");
    expect(res.merged).toContain(">>>>>>> remote");
  });
});
