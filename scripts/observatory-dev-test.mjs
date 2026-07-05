// Copyright 2026 zw3rk pte. ltd. / Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// observatory-dev-test.mjs — node:test tests for the Phase-2 comment overlay logic.
//
// Covers:
//   - latestComments()  — JSONL parsing + last-status-wins semantics
//   - stableSelector()  — CSS selector generation with mock DOM elements
//
// Run:
//   node --test scripts/observatory-dev-test.mjs
// or via the Makefile:
//   make observatory-dev-test

import { test } from "node:test";
import assert from "node:assert/strict";
import { latestComments, stableSelector } from "./observatory-dev-core.mjs";

// ── latestComments ────────────────────────────────────────────────────────────

/** Convenience: build a minimal full-comment JSON line. */
function commentLine(fields) {
  return JSON.stringify({
    id: "c-1",
    ts: "2026-07-05T10:00:00.000Z",
    url: "http://localhost:8788/",
    selector: "#block-count",
    rect: { x: 10, y: 20, w: 100, h: 30 },
    elementHtml: "<div id=\"block-count\">42</div>",
    comment: "Change the colour to red",
    status: "open",
    ...fields,
  });
}

/** Convenience: build a status-update (resolve) JSON line. */
function statusLine(id, status) {
  return JSON.stringify({ id, status, ts: "2026-07-05T11:00:00.000Z" });
}

test("latestComments — empty input returns []", () => {
  assert.deepEqual(latestComments([]), []);
});

test("latestComments — blank lines and malformed JSON are ignored", () => {
  assert.deepEqual(latestComments(["", "   ", "not-json", "{}"]), []);
});

test("latestComments — record without id is ignored", () => {
  assert.deepEqual(
    latestComments([JSON.stringify({ ts: "T", url: "U", selector: "S", comment: "C", status: "open" })]),
    [],
  );
});

test("latestComments — single open comment is returned as-is", () => {
  const result = latestComments([commentLine()]);
  assert.equal(result.length, 1);
  assert.equal(result[0].id, "c-1");
  assert.equal(result[0].status, "open");
  assert.equal(result[0].comment, "Change the colour to red");
});

test("latestComments — resolve event flips status to resolved", () => {
  const result = latestComments([commentLine(), statusLine("c-1", "resolved")]);
  assert.equal(result.length, 1);
  assert.equal(result[0].status, "resolved");
  // Core comment data is preserved
  assert.equal(result[0].comment, "Change the colour to red");
  assert.equal(result[0].selector, "#block-count");
});

test("latestComments — last status wins (resolved then re-opened)", () => {
  const lines = [
    commentLine(),
    statusLine("c-1", "resolved"),
    statusLine("c-1", "open"),   // re-opened after resolution
  ];
  const result = latestComments(lines);
  assert.equal(result.length, 1);
  assert.equal(result[0].status, "open");
});

test("latestComments — duplicate base records: first occurrence wins as base", () => {
  const first  = commentLine({ comment: "first occurrence" });
  const second = commentLine({ comment: "second occurrence (ignored as base)" });
  const result = latestComments([first, second]);
  assert.equal(result.length, 1);
  assert.equal(result[0].comment, "first occurrence");
});

test("latestComments — multiple comments sorted by creation time", () => {
  const c1 = commentLine({ id: "c-1", ts: "2026-07-05T10:02:00.000Z" });
  const c2 = commentLine({ id: "c-2", ts: "2026-07-05T10:01:00.000Z" });
  const c3 = commentLine({ id: "c-3", ts: "2026-07-05T10:03:00.000Z" });
  const result = latestComments([c1, c2, c3]);
  assert.equal(result.length, 3);
  assert.equal(result[0].id, "c-2"); // earliest
  assert.equal(result[1].id, "c-1");
  assert.equal(result[2].id, "c-3"); // latest
});

test("latestComments — status update for unknown id is silently ignored", () => {
  // The status line has no matching base record, so nothing is in the output
  const result = latestComments([statusLine("c-missing", "resolved")]);
  assert.deepEqual(result, []);
});

test("latestComments — elementHtml is preserved unchanged", () => {
  const line = commentLine({ elementHtml: "<button class=\"primary\">Submit</button>" });
  const result = latestComments([line]);
  assert.equal(result[0].elementHtml, "<button class=\"primary\">Submit</button>");
});

// ── stableSelector ────────────────────────────────────────────────────────────

/**
 * Build a minimal mock DOM element compatible with stableSelector's interface.
 * Optional: id, tag (default "DIV"), dataset, parent, prevSib.
 */
function el(opts = {}) {
  return {
    id:                     opts.id   || "",
    tagName:                (opts.tag  || "div").toUpperCase(),
    dataset:                opts.data || {},
    previousElementSibling: opts.prev || null,
    parentElement:          opts.par  || null,
  };
}

test("stableSelector — id takes priority and is returned as #id", () => {
  assert.equal(stableSelector(el({ id: "my-panel" })), "#my-panel");
});

test("stableSelector — id with CSS-special chars is escaped", () => {
  // A dot in an id must be escaped so it isn't read as a class selector
  const result = stableSelector(el({ id: "a.b" }));
  assert.equal(result, "#a\\.b");
});

test("stableSelector — first data-* attribute used when no id", () => {
  const result = stableSelector(el({ tag: "span", data: { panel: "blocks" } }));
  assert.equal(result, '[data-panel="blocks"]');
});

test("stableSelector — data-* with quotes is skipped; falls through to nth-of-type", () => {
  // A value containing a double-quote cannot be safely placed in a [data-x="…"] selector
  const body = el({ tag: "body" });
  const div  = el({ tag: "div", data: { label: 'say "hi"' }, par: body });
  const result = stableSelector(div);
  // Falls through to nth-of-type since the data value contains quotes
  assert.equal(result, "div:nth-of-type(1)");
});

test("stableSelector — nth-of-type(1) when first and only child", () => {
  const body = el({ tag: "body" });
  const div  = el({ tag: "div", par: body });
  assert.equal(stableSelector(div), "div:nth-of-type(1)");
});

test("stableSelector — nth-of-type counts only same-tag predecessors", () => {
  const body = el({ tag: "body" });
  // DOM order: <div>, <p>, <div>  — our element is the 2nd div, not the 3rd element
  const div1 = el({ tag: "div", par: body });
  const p    = el({ tag: "p",   par: body, prev: div1 });
  const div2 = el({ tag: "div", par: body, prev: p });
  assert.equal(stableSelector(div2), "div:nth-of-type(2)");
});

test("stableSelector — builds a full ancestor path up to body", () => {
  const body  = el({ tag: "body" });
  const main  = el({ tag: "main", par: body });
  const sec   = el({ tag: "section", par: main });
  const span  = el({ tag: "span", par: sec });
  assert.equal(stableSelector(span), "main:nth-of-type(1) > section:nth-of-type(1) > span:nth-of-type(1)");
});

test("stableSelector — stops at BODY and does not include it in the path", () => {
  const body = el({ tag: "body" });
  const div  = el({ tag: "div", par: body });
  // The path must NOT start with "body > "
  const result = stableSelector(div);
  assert.equal(result, "div:nth-of-type(1)");
  assert.ok(!result.startsWith("body"));
});

test("stableSelector — el with no id/data/parent returns bare tag", () => {
  const result = stableSelector(el({ tag: "section" }));
  assert.equal(result, "section:nth-of-type(1)");
});
