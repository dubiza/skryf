export interface MergeResult {
  merged: string;
  clean: boolean;
  conflictCount: number;
}

interface LineEditHunk {
  baseStart: number;
  baseEnd: number;
  lines: string[];
}

function splitLines(text: string): string[] {
  if (text === "") return [];
  return text.split(/\r?\n/);
}

/**
 * Computes line-level edit hunks transforming `base` into `target` using LCS.
 * Uses prefix/suffix trimming to keep DP memory small for typical Markdown notes.
 */
function diffLines(base: string[], target: string[]): LineEditHunk[] {
  let prefix = 0;
  const minLen = Math.min(base.length, target.length);
  while (prefix < minLen && base[prefix] === target[prefix]) {
    prefix++;
  }

  let baseEnd = base.length;
  let targetEnd = target.length;
  while (baseEnd > prefix && targetEnd > prefix && base[baseEnd - 1] === target[targetEnd - 1]) {
    baseEnd--;
    targetEnd--;
  }

  const bSlice = base.slice(prefix, baseEnd);
  const tSlice = target.slice(prefix, targetEnd);
  const m = bSlice.length;
  const n = tSlice.length;

  if (m === 0 && n === 0) return [];
  if (m === 0 || n === 0) {
    return [{ baseStart: prefix, baseEnd: prefix + m, lines: tSlice }];
  }

  // Fallback for very large single-shot diffs to avoid excessive DP memory in Workers (128MB cap)
  if (m * n > 250_000) {
    return [{ baseStart: prefix, baseEnd: prefix + m, lines: tSlice }];
  }

  // Standard LCS table with Uint32Array rows for speed and low memory overhead
  const dp: Uint32Array[] = new Array(m + 1);
  for (let i = 0; i <= m; i++) {
    dp[i] = new Uint32Array(n + 1);
  }

  for (let i = m - 1; i >= 0; i--) {
    const row = dp[i]!;
    const nextRow = dp[i + 1]!;
    const bLine = bSlice[i];
    for (let j = n - 1; j >= 0; j--) {
      if (bLine === tSlice[j]) {
        row[j] = (nextRow[j + 1] ?? 0) + 1;
      } else {
        const down = nextRow[j] ?? 0;
        const right = row[j + 1] ?? 0;
        row[j] = down >= right ? down : right;
      }
    }
  }

  // Walk LCS to collect contiguous non-equal hunks
  const hunks: LineEditHunk[] = [];
  let i = 0;
  let j = 0;
  let hunkBaseStart = -1;
  let hunkTargetStart = -1;

  const flush = (bEnd: number, tEnd: number) => {
    if (hunkBaseStart !== -1) {
      hunks.push({
        baseStart: prefix + hunkBaseStart,
        baseEnd: prefix + bEnd,
        lines: tSlice.slice(hunkTargetStart, tEnd),
      });
      hunkBaseStart = -1;
      hunkTargetStart = -1;
    }
  };

  while (i < m && j < n) {
    if (bSlice[i] === tSlice[j]) {
      flush(i, j);
      i++;
      j++;
    } else {
      if (hunkBaseStart === -1) {
        hunkBaseStart = i;
        hunkTargetStart = j;
      }
      const down = dp[i + 1]?.[j] ?? 0;
      const right = dp[i]?.[j + 1] ?? 0;
      if (down >= right) {
        i++;
      } else {
        j++;
      }
    }
  }

  if (i < m || j < n) {
    if (hunkBaseStart === -1) {
      hunkBaseStart = i;
      hunkTargetStart = j;
    }
    flush(m, n);
  } else {
    flush(i, j);
  }

  return hunks;
}

function linesEqual(a: string[], b: string[]): boolean {
  if (a.length !== b.length) return false;
  for (let i = 0; i < a.length; i++) {
    if (a[i] !== b[i]) return false;
  }
  return true;
}

function hunksOverlap(a: LineEditHunk, b: LineEditHunk): boolean {
  // Two insertions at the exact same position overlap unless their text matches
  if (a.baseStart === a.baseEnd && b.baseStart === b.baseEnd) {
    return a.baseStart === b.baseStart;
  }
  // Insertion strictly inside a replacement/deletion range overlaps
  if (a.baseStart === a.baseEnd) {
    return a.baseStart >= b.baseStart && a.baseStart <= b.baseEnd;
  }
  if (b.baseStart === b.baseEnd) {
    return b.baseStart >= a.baseStart && b.baseStart <= a.baseEnd;
  }
  return a.baseStart < b.baseEnd && b.baseStart < a.baseEnd;
}

/**
 * Dependency-free 3-way Markdown line merge.
 * Non-overlapping edits on different lines/sections auto-merge cleanly.
 * Overlapping edits to the same region return `clean: false` with conflict markers.
 */
export function threeWayMergeMarkdown(baseText: string, oursText: string, theirsText: string): MergeResult {
  if (oursText === theirsText) {
    return { merged: oursText, clean: true, conflictCount: 0 };
  }
  if (oursText === baseText) {
    return { merged: theirsText, clean: true, conflictCount: 0 };
  }
  if (theirsText === baseText) {
    return { merged: oursText, clean: true, conflictCount: 0 };
  }

  const newline = oursText.includes("\r\n") || theirsText.includes("\r\n") ? "\r\n" : "\n";
  const base = splitLines(baseText);
  const ours = splitLines(oursText);
  const theirs = splitLines(theirsText);

  const oursHunks = diffLines(base, ours);
  const theirsHunks = diffLines(base, theirs);

  const output: string[] = [];
  let cursor = 0;
  let oi = 0;
  let ti = 0;
  let conflictCount = 0;

  while (oi < oursHunks.length || ti < theirsHunks.length) {
    const oh = oursHunks[oi];
    const th = theirsHunks[ti];

    if (oh && (!th || oh.baseEnd < th.baseStart || (oh.baseEnd === th.baseStart && !hunksOverlap(oh, th)))) {
      output.push(...base.slice(cursor, oh.baseStart));
      output.push(...oh.lines);
      cursor = oh.baseEnd;
      oi++;
      continue;
    }

    if (th && (!oh || th.baseEnd < oh.baseStart || (th.baseEnd === oh.baseStart && !hunksOverlap(oh, th)))) {
      output.push(...base.slice(cursor, th.baseStart));
      output.push(...th.lines);
      cursor = th.baseEnd;
      ti++;
      continue;
    }

    // Group transitively overlapping hunks from both sides
    if (!oh || !th) break;
    const startOi = oi;
    const startTi = ti;
    let regionStart = Math.min(oh.baseStart, th.baseStart);
    let regionEnd = Math.max(oh.baseEnd, th.baseEnd);
    oi++;
    ti++;

    let expanded = true;
    while (expanded) {
      expanded = false;
      const nextOh = oursHunks[oi];
      if (nextOh && nextOh.baseStart <= regionEnd) {
        regionEnd = Math.max(regionEnd, nextOh.baseEnd);
        oi++;
        expanded = true;
      }
      const nextTh = theirsHunks[ti];
      if (nextTh && nextTh.baseStart <= regionEnd) {
        regionEnd = Math.max(regionEnd, nextTh.baseEnd);
        ti++;
        expanded = true;
      }
    }

    const applySlice = (hunks: LineEditHunk[]): string[] => {
      const result: string[] = [];
      let pos = regionStart;
      for (const h of hunks) {
        result.push(...base.slice(pos, h.baseStart));
        result.push(...h.lines);
        pos = h.baseEnd;
      }
      result.push(...base.slice(pos, regionEnd));
      return result;
    };

    const oursInRegion = oursHunks.slice(startOi, oi);
    const theirsInRegion = theirsHunks.slice(startTi, ti);

    const oursLines = applySlice(oursInRegion);
    const theirsLines = applySlice(theirsInRegion);

    output.push(...base.slice(cursor, regionStart));
    if (linesEqual(oursLines, theirsLines)) {
      output.push(...oursLines);
    } else {
      conflictCount++;
      output.push("<<<<<<< local");
      output.push(...oursLines);
      output.push("=======");
      output.push(...theirsLines);
      output.push(">>>>>>> remote");
    }
    cursor = regionEnd;
  }

  output.push(...base.slice(cursor));

  return {
    merged: output.join(newline),
    clean: conflictCount === 0,
    conflictCount,
  };
}
