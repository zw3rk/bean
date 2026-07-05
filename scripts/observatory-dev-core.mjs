// Copyright 2026 zw3rk pte. ltd. / Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// observatory-dev-core.mjs — Pure utility functions for the Observatory comment overlay.
//
// These are extracted from the dev server so that tests can import them without
// triggering fs.watch, HTTP server startup, or any side-effects.  The browser-side
// dev-annotate.js duplicates stableSelector inline (same algorithm; no shared module
// across the browser/Node boundary).

// ── JSONL comment store helpers ──────────────────────────────────────────────

/**
 * Parse an array of raw JSONL text lines and return the latest state per comment id.
 *
 * Rules:
 *  - A "full comment" line has both a `comment` field (user text) and a `url` field.
 *    The first such line for a given id is the canonical base record.
 *  - A "status update" line has an `id` and `status` field.  The *last* such line wins
 *    (last-status-wins).  Resolve events look like: {id, status:"resolved", ts}.
 *  - Blank lines and malformed JSON are silently skipped.
 *  - Records without an `id` are ignored.
 *
 * Returns an array sorted by original comment creation time (oldest first).
 *
 * @param {string[]} lines  raw text lines from comments.jsonl (may include blanks)
 * @returns {object[]}      merged comment records
 */
export function latestComments(lines) {
  /** @type {Map<string, object>} id → first full comment record */
  const base = new Map();
  /** @type {Map<string, object>} id → latest status-only update */
  const overrides = new Map();

  for (const line of lines) {
    const trimmed = line.trim();
    if (!trimmed) continue;
    let rec;
    try { rec = JSON.parse(trimmed); } catch { continue; }
    if (!rec.id) continue;

    // Full comment record: has both user text ("comment") and "url"
    if ("comment" in rec && "url" in rec) {
      if (!base.has(rec.id)) {
        // Preserve creation time separately so merging a resolve event doesn't lose it
        base.set(rec.id, { ...rec, createdAt: rec.ts });
      }
    }

    // Any record carrying "status" participates in last-status-wins
    if ("status" in rec) {
      overrides.set(rec.id, rec); // last one overwrites earlier ones
    }
  }

  const result = [];
  for (const [id, baseRec] of base) {
    const ov = overrides.get(id);
    // Merge: apply the latest status override but keep base fields + createdAt
    result.push(ov ? { ...baseRec, status: ov.status } : baseRec);
  }

  // Sort oldest-first by creation time (ISO string lexicographic order is correct)
  result.sort((a, b) => (a.createdAt < b.createdAt ? -1 : a.createdAt > b.createdAt ? 1 : 0));
  return result;
}

// ── Stable CSS selector ───────────────────────────────────────────────────────

/**
 * Compute a stable unique CSS selector for a DOM element (or a mock with the same
 * interface).  Works in both browser and Node (for testing with mock DOM objects).
 *
 * Priority:
 *   1. `#id`                   — most stable; id attributes are developer-controlled.
 *   2. `[data-<k>="<v>"]`      — first data-* attribute; also developer-controlled.
 *   3. `tag:nth-of-type(n) > …` path up to <body> — structural fallback.
 *
 * The element interface required:
 *   - `id`                  string (may be empty)
 *   - `tagName`             string (e.g. "DIV")
 *   - `dataset`             object / DOMStringMap  (key→value pairs)
 *   - `previousElementSibling`  element | null
 *   - `parentElement`       element | null
 *
 * @param {object} el
 * @returns {string}
 */
export function stableSelector(el) {
  // 1. id — escape CSS special characters that are not valid in an unquoted selector
  if (el.id) {
    return "#" + el.id.replace(/([^\w-])/g, "\\$1");
  }

  // 2. First data-* attribute with a plain-string value (no quotes)
  const dataset = el.dataset || {};
  for (const [k, v] of Object.entries(dataset)) {
    // Skip values containing quotes (would need escaping — keep it simple)
    if (v && !v.includes('"') && !v.includes("'")) {
      return `[data-${k}="${v}"]`;
    }
  }

  // 3. nth-of-type path from body
  const parts = [];
  let cur = el;
  while (cur && cur.tagName) {
    const tag = cur.tagName.toUpperCase();
    if (tag === "BODY" || tag === "HTML") break;

    const tagLower = cur.tagName.toLowerCase();
    // Count only same-tag preceding siblings
    let nth = 1;
    let sib = cur.previousElementSibling;
    while (sib) {
      if (sib.tagName && sib.tagName.toUpperCase() === tag) nth++;
      sib = sib.previousElementSibling;
    }
    parts.unshift(`${tagLower}:nth-of-type(${nth})`);
    cur = cur.parentElement;
  }
  return parts.length ? parts.join(" > ") : (el.tagName || "div").toLowerCase();
}
