// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// +/- tests for the pure SVG renderer (renderChainSvg) — the static layer of the live chain view
// (lode/plan/bean-sentry-live-chain-view.md §5). The renderer is plain browser-native JS; node:test
// imports the .js ESM directly. We assert over small fixture ChainLayouts: the <svg> root, one node
// per block on the centre lane, a strand block sitting at a different y, the loser/orphan colour,
// edges present, and an empty layout that returns (no throw) with no node.

import { test } from "node:test";
import assert from "node:assert/strict";
import {
  renderChainSvg,
  blockX,
  laneY,
  colorForRole,
} from "../public/chain-render.js";
import type { ChainLayout, PlacedBlock } from "../src/chain-types.ts";

// ── fixture helpers ──────────────────────────────────────────────────────────────────────────────

/** A PlacedBlock with sane defaults; override only what a test cares about. */
function placed(
  hash: string,
  prevHash: string,
  blockNo: number,
  opts: Partial<PlacedBlock> = {},
): PlacedBlock {
  return {
    hash,
    prevHash,
    slot: opts.slot ?? blockNo,
    blockNo,
    pool: opts.pool ?? "POOL",
    ticker: opts.ticker ?? "",
    poolName: opts.poolName ?? "",
    firstSeenNs: opts.firstSeenNs ?? String(blockNo * 1000),
    sensors: opts.sensors ?? 1,
    bodySize: opts.bodySize ?? 0,
    lane: opts.lane ?? 0,
    role: opts.role ?? "spine",
  };
}

function layout(blocks: PlacedBlock[]): ChainLayout {
  const nos = blocks.map((b) => b.blockNo);
  const spine = blocks.filter((b) => b.lane === 0).map((b) => b.hash);
  return {
    network: "preview",
    blocks,
    spine,
    tip: blocks.length ? blocks[blocks.length - 1].hash : null,
    minBlockNo: nos.length ? Math.min(...nos) : 0,
    maxBlockNo: nos.length ? Math.max(...nos) : 0,
  };
}

/** Count block nodes — one <g data-hash> per block (each block now draws 2 rects: capacity + fill). */
function countNodes(svg: string): number {
  return (svg.match(/<g data-hash=/g) || []).length;
}

/** Pull the `y` centre of a node by extracting the rect for a given block hash's <g>. */
function nodeRectY(svg: string, hash: string): number {
  const g = svg.match(new RegExp(`<g data-hash="${hash}"[^>]*>(.*?)</g>`));
  assert.ok(g, `expected a <g> for ${hash}`);
  // Anchor on the leading space so we match the `y=` attribute, not `opacit·y="0.28"` on the rect.
  const m = g![1].match(/<rect [^>]* y="([\d.]+)"/);
  assert.ok(m, `expected a rect with y for ${hash}`);
  return Number(m![1]);
}

// ── tests ──────────────────────────────────────────────────────────────────────────────────────

test("renders an <svg> root for a simple spine", () => {
  const svg = renderChainSvg(
    layout([placed("a", "gen", 10), placed("b", "a", 11), placed("c", "b", 12)]),
  );
  assert.match(svg, /^<svg [^>]*>/, "starts with an <svg ...> root");
  assert.match(svg, /<\/svg>$/, "closes the <svg> root");
  assert.match(svg, /viewBox="0 0 \d+ \d+"/, "has a viewBox");
});

test("a spine of N blocks yields N nodes all on the centre lane (same y)", () => {
  const lo = layout([
    placed("a", "gen", 10),
    placed("b", "a", 11),
    placed("c", "b", 12),
    placed("d", "c", 13),
  ]);
  const svg = renderChainSvg(lo);
  assert.equal(countNodes(svg), 4, "one node per block");
  // All four sit on lane 0 → identical y.
  const ys = ["a", "b", "c", "d"].map((h) => nodeRectY(svg, h));
  assert.ok(
    ys.every((y) => y === ys[0]),
    `all spine nodes share a y (got ${ys.join(",")})`,
  );
});

test("a strand block (lane != 0) is rendered at a different y than the spine", () => {
  // a→b spine; c is a competitor at height 11 on lane +1 (above), hanging off a.
  const lo = layout([
    placed("a", "gen", 10),
    placed("b", "a", 11),
    placed("c", "a", 11, { lane: 1, role: "undecided" }),
  ]);
  const svg = renderChainSvg(lo);
  const ySpine = nodeRectY(svg, "b");
  const yStrand = nodeRectY(svg, "c");
  assert.notEqual(yStrand, ySpine, "strand y differs from spine y");
  // lane +1 is ABOVE → smaller y.
  assert.ok(yStrand < ySpine, "lane +1 sits above the spine (smaller y)");
});

test("a 'loser' block renders with the orphan colour (var(--bad))", () => {
  const lo = layout([
    placed("a", "gen", 10),
    placed("b", "a", 11),
    placed("x", "a", 11, { lane: -1, role: "loser" }),
  ]);
  const svg = renderChainSvg(lo);
  // The loser's <g> must carry the bad fill.
  const g = svg.match(/<g data-hash="x"[^>]*>(.*?)<\/g>/);
  assert.ok(g, "loser node present");
  assert.match(g![1], /fill="var\(--bad\)"/, "loser fill is var(--bad)");
  // And the spine block keeps the accent colour.
  const gs = svg.match(/<g data-hash="b"[^>]*>(.*?)<\/g>/);
  assert.match(gs![1], /fill="var\(--accent\)"/, "spine fill is var(--accent)");
});

test("edges are present: a <line> for same-lane, a <path> curve for a strand", () => {
  const lo = layout([
    placed("a", "gen", 10),
    placed("b", "a", 11),
    placed("c", "a", 11, { lane: 1, role: "undecided" }),
  ]);
  const svg = renderChainSvg(lo);
  assert.match(svg, /<line /, "a straight edge exists (b→a, same lane)");
  assert.match(svg, /<path /, "a curved strand edge exists (c→a, lane differs)");
});

test("a dangling parent renders a left-entering stub, not a crash", () => {
  // 'a' references a parent not in the layout → a dashed stub, and still a node.
  const svg = renderChainSvg(layout([placed("a", "off-window", 10)]));
  assert.equal(countNodes(svg), 1, "the block is still rendered");
  assert.match(svg, /stroke-dasharray/, "a dashed entry stub is drawn");
});

test("an EMPTY layout returns without throwing and contains no node", () => {
  const empty: ChainLayout = {
    network: "preview",
    blocks: [],
    spine: [],
    tip: null,
    minBlockNo: 0,
    maxBlockNo: 0,
  };
  let svg = "";
  assert.doesNotThrow(() => {
    svg = renderChainSvg(empty);
  });
  assert.match(svg, /^<svg /, "placeholder is still an <svg>");
  assert.equal(countNodes(svg), 0, "no node elements");
});

test("renderChainSvg does not throw on null/undefined layout", () => {
  // @ts-expect-error — deliberately exercising the defensive path.
  assert.doesNotThrow(() => renderChainSvg(null));
  // @ts-expect-error
  assert.doesNotThrow(() => renderChainSvg(undefined));
});

test("a <title> tooltip carries hash/slot/blockNo/sensors", () => {
  const svg = renderChainSvg(
    layout([placed("abc123def456ghi789", "gen", 42, { slot: 999, sensors: 3 })]),
  );
  assert.match(svg, /<title>[^<]*slot 999[^<]*block 42[^<]*3 sensors/);
});

test("each block <g> carries data-* facts for the click-to-expand detail", () => {
  const svg = renderChainSvg(layout([placed("h1", "h0", 77, { slot: 555, pool: "POOLX", sensors: 4 })]));
  const g = svg.match(/<g data-hash="h1"[^>]*>/);
  assert.ok(g, "block <g> present");
  assert.match(g![0], /data-block-no="77"/);
  assert.match(g![0], /data-slot="555"/);
  assert.match(g![0], /data-pool="POOLX"/);
  assert.match(g![0], /data-sensors="4"/);
  assert.match(g![0], /data-prev="h0"/);
});

test("the under-block label is the SLANTED block number, inside the <g> so it animates with the node", () => {
  const svg = renderChainSvg(layout([placed("h1", "h0", 4413207)]));
  const g = svg.match(/<g data-hash="h1"[^>]*>(.*?)<\/g>/);
  assert.ok(g, "block <g> present");
  assert.match(g![1], /<text[^>]*transform="rotate\(-40 /); // slanted so consecutive numbers don't collide
  assert.match(g![1], />4413207<\/text>/); // the label is the block number, not the pool hash
});

test("a pool ticker is drawn ABOVE a block when tickerOf resolves its pool", () => {
  const named = renderChainSvg(layout([placed("h1", "h0", 5, { pool: "POOLX" })]), {
    tickerOf: (p) => (p === "POOLX" ? "BEAN" : ""),
  });
  const g = named.match(/<g data-hash="h1"[^>]*>(.*?)<\/g>/);
  assert.ok(g, "block <g> present");
  assert.match(g![1], />BEAN<\/text>/); // ticker label present, inside the <g> (animates with the node)
  const bare = renderChainSvg(layout([placed("h2", "h0", 6, { pool: "POOLY" })]), { tickerOf: () => "" });
  assert.ok(!/BEAN/.test(bare), "an unresolved pool never borrows another pool's ticker");
});

test("#2a: a block's own resolved ticker labels it — even when tickerOf (top-100 map) is empty", () => {
  // The durable fix carries the ticker IN the layout (b.ticker), so a producer OUTSIDE the top-100
  // /v1/pools panel — tickerOf returns "" for it — is still labeled from the chain-window row itself.
  const svg = renderChainSvg(layout([placed("h1", "h0", 5, { pool: "rareissuer", ticker: "RARE" })]), {
    tickerOf: () => "", // the top-100 map does NOT know this producer
  });
  const g = svg.match(/<g data-hash="h1"[^>]*>(.*?)<\/g>/);
  assert.ok(g, "block <g> present");
  assert.match(g![1], />RARE<\/text>/, "the layout-carried ticker labels the block, no top-100 needed");
  // The resolved ticker + pool name are also exposed as data-* so the click-detail reads them directly.
  assert.match(g![0], /data-ticker="RARE"/);
});

test("#2a: an unresolved producer renders as the short pool id, never blank", () => {
  // Item 3: residual '' tickers (pool_dim under-coverage) must still identify the producer — we draw
  // the shortened issuer hash instead of nothing, so no block in the hero is anonymously blank.
  const pool = "0123456789abcdef0123456789abcdef0123456789abcdef01234567"; // 56-hex issuer key hash
  const svg = renderChainSvg(layout([placed("h1", "h0", 5, { pool })]), { tickerOf: () => "" });
  const g = svg.match(/<g data-hash="h1"[^>]*>(.*?)<\/g>/);
  assert.ok(g, "block <g> present");
  assert.match(g![1], />01234567…234567<\/text>/, "short pool id (head…tail) shown above the block");
});

test("#2a: a block with neither a ticker nor a pool id draws no producer label (no empty text)", () => {
  const svg = renderChainSvg(layout([placed("h1", "h0", 5, { pool: "" })]), { tickerOf: () => "" });
  const g = svg.match(/<g data-hash="h1"[^>]*>(.*?)<\/g>/);
  assert.ok(g, "block <g> present");
  // The only <text> in the <g> is the block-number label; no empty/whitespace producer label.
  assert.ok(!/font-weight="600"/.test(g![1]), "no ticker label when there is nothing to name");
});

test("a block draws a fullness fill (capacity rect + solid fill ∝ bodySize) and reports % in the tooltip", () => {
  const svg = renderChainSvg(layout([placed("h1", "h0", 5, { bodySize: 45056 })])); // ~50% of 90112
  const g = svg.match(/<g data-hash="h1"[^>]*>(.*?)<\/g>/);
  assert.ok(g, "block <g> present");
  assert.match(g![0], /data-body-size="45056"/);
  assert.equal((g![1].match(/<rect /g) || []).length, 2, "a faint capacity rect + a solid fill rect");
  assert.match(g![1], /opacity="0.28"/); // the capacity rect
  assert.match(svg, /50% full/); // tooltip
  // bodySize 0 (a sensor predating capture) → no fullness shown; renders solid (like before).
  assert.ok(!/% full/.test(renderChainSvg(layout([placed("h2", "h0", 6)]))), "no fullness when bodySize unknown");
});

// ── pure helper unit tests ───────────────────────────────────────────────────────────────────────

test("blockX places newest on the right (monotonic in blockNo)", () => {
  const x10 = blockX(10, 10, 46, 28);
  const x11 = blockX(11, 10, 46, 28);
  const x12 = blockX(12, 10, 46, 28);
  assert.equal(x10, 28, "first block sits at the left margin");
  assert.ok(x11 > x10 && x12 > x11, "x increases with block height");
  assert.equal(x12 - x11, 46, "step equals spacing");
});

test("laneY: +1 is above (smaller y), -1 is below (larger y)", () => {
  const center = 100;
  assert.equal(laneY(0, center, 34), 100);
  assert.equal(laneY(1, center, 34), 66, "lane +1 above centre");
  assert.equal(laneY(-1, center, 34), 134, "lane -1 below centre");
});

test("colorForRole maps roles to the right CSS vars", () => {
  assert.equal(colorForRole("spine"), "var(--accent)");
  assert.equal(colorForRole("winner"), "var(--accent)");
  assert.equal(colorForRole("loser"), "var(--bad)");
  assert.equal(colorForRole("undecided"), "var(--warn)");
  assert.equal(colorForRole("anything-else"), "var(--warn)", "default is amber");
});
