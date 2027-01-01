export {
  VAULT_SCOPES,
  hasScope,
  isPathAllowed,
  type ChangeRecord,
  type FileRecord,
  type NoteChunk,
  type ParsedHeading,
  type ParsedMarkdownNote,
  type ParsedTask,
  type ParsedWikiLink,
  type VaultScope,
} from "./types";

export {
  chunkNoteForEmbeddings,
  extractInlineTagsFromLine,
  extractWikiLinksFromLine,
  getBasenameWithoutMd,
  parseMarkdownNote,
  sanitizeFtsQuery,
  splitFrontmatter,
  stripInlineCode,
} from "./parser";

export {
  appendToSectionOrEnd,
  buildKnownPathsIndex,
  resolveWikiLinkTarget,
  rewriteWikiLinksOnMove,
  stripMdExtension,
  updateFrontmatterContent,
  type KnownPathsIndex,
} from "./links";

export { threeWayMergeMarkdown, type MergeResult } from "./merge";
