// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Pure, browser-native SVG renderer for the bean-sentry live chain view
// (lode/plan/bean-sentry-live-chain-view.md §5). Given a ChainLayout (the shape the pure ChainModel
// produces — see ../src/chain-types.ts), this returns an SVG markup *string*. It is deliberately a
// plain ES module (no bundler, no TypeScript): public/ is served verbatim to browsers, so this file
// loads via <script type="module"> with zero build step.
//
// Layout convention (matches the plan):
//   - x by block height: newest on the RIGHT. x = (blockNo - minBlockNo) * spacing.
//   - lanes map to y: lane 0 = the spine centre; +1 above (smaller y), -1 below (larger y).
//   - role drives colour via the SPA's CSS variables (--accent / --bad / --warn).
//
// The function is pure: it never touches the DOM and is deterministic for a given (layout, opts).
// Small helpers (blockX, laneY, colorForRole) are exported so they can be unit-tested directly.

/**
 * @typedef {import("../src/chain-types.ts").ChainLayout} ChainLayout
 * @typedef {import("../src/chain-types.ts").PlacedBlock} PlacedBlock
 */

// ── tunables (overridable via opts) ────────────────────────────────────────────────────────────────

/** Default geometry. All distances are SVG user units (the SVG renders at a fixed HEIGHT and scrolls
 * horizontally, so these are roughly the on-screen px when the lane range is ~1). Bigger blocks +
 * wider spacing so the slanted block-number labels never collide. Keep chain-stream.js GEOM_DEFAULTS
 * in sync (only the centre-affecting subset matters there). */
const DEFAULTS = Object.freeze({
  spacing: 70, // horizontal step per block height
  laneHeight: 56, // vertical step per lane
  nodeW: 30, // node rect width
  nodeH: 24, // node rect height
  marginX: 44, // left/right padding so edge stubs + labels have room
  marginY: 60, // top/bottom padding (room for the slanted labels below the lowest lane)
});

/** Protocol maxBlockBodySize (~88 KB on current Cardano) — the denominator for per-block fullness. */
const MAX_BLOCK_BODY = 90112;

// ── pure geometry helpers (exported for unit tests) ─────────────────────────────────────────────────

/**
 * Horizontal centre of a block: dense by block height, newest on the right.
 * @param {number} blockNo
 * @param {number} minBlockNo
 * @param {number} spacing
 * @param {number} marginX
 * @returns {number}
 */
export function blockX(blockNo, minBlockNo, spacing, marginX) {
  return marginX + (blockNo - minBlockNo) * spacing;
}

/**
 * Vertical centre of a lane. lane 0 = centre; +1 is ABOVE (smaller y), -1 is BELOW (larger y).
 * @param {number} lane
 * @param {number} centerY
 * @param {number} laneHeight
 * @returns {number}
 */
export function laneY(lane, centerY, laneHeight) {
  return centerY - lane * laneHeight;
}

/**
 * Map a PlacedBlock role to a CSS-variable fill. The renderer emits `var(--x)` so colours stay in
 * sync with the SPA theme (defined on :root in index.html).
 *   spine   → --accent (green, the best chain)
 *   winner  → --accent (a rare off-spine resolved winner; still "the good chain")
 *   loser   → --bad    (red; orphaned)
 *   undecided/other → --warn (amber; unsettled)
 * @param {string} role
 * @returns {string} a CSS color expression, e.g. "var(--accent)"
 */
export function colorForRole(role) {
  switch (role) {
    case "spine":
    case "winner":
      return "var(--accent)";
    case "loser":
      return "var(--bad)";
    case "undecided":
    default:
      return "var(--warn)";
  }
}

// ── small string utilities ───────────────────────────────────────────────────────────────────────

/** Shorten a hash for labels/tooltips (head…tail). Tolerant of short/empty input. */
function shortHash(h) {
  if (!h) return "";
  return h.length > 16 ? h.slice(0, 8) + "…" + h.slice(-6) : h;
}

/** Escape the handful of characters that would break XML attribute/text content. */
function esc(s) {
  return String(s ?? "")
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;");
}

// ── the renderer ───────────────────────────────────────────────────────────────────────────────────

/**
 * Render a ChainLayout to an SVG markup string (pure; does not touch the DOM).
 *
 * @param {ChainLayout} layout the laid-out chain (blocks with lane+role; see chain-types.ts).
 * @param {object} [opts] geometry overrides (spacing, laneHeight, nodeW, nodeH, marginX, marginY).
 * @returns {string} SVG markup. An empty layout yields a tiny placeholder SVG (never throws).
 */
export function renderChainSvg(layout, opts = {}) {
  const cfg = { ...DEFAULTS, ...opts };
  // Optional pool→ticker accessor — a LEGACY fallback (the old top-100 /v1/pools map, window.__poolBy).
  // Since #2a the ticker rides the layout (b.ticker, resolved in the chain-window query), so this is only
  // consulted when a block has no resolved ticker of its own (e.g. a just-pushed header pre-reconcile).
  const tickerOf = typeof opts.tickerOf === "function" ? opts.tickerOf : null;

  // Defensive: an absent/empty layout must render a harmless placeholder, never crash. This is the
  // path the embedded demo / a late SSE join hits before any block has arrived.
  const blocks = layout && Array.isArray(layout.blocks) ? layout.blocks : [];
  if (blocks.length === 0) {
    return (
      `<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 240 40" ` +
      `role="img" aria-label="empty chain">` +
      `<text x="12" y="24" fill="var(--dim)" font-family="ui-monospace,Menlo,monospace" ` +
      `font-size="12">no blocks yet</text></svg>`
    );
  }

  const minBlockNo = layout.minBlockNo;
  const maxBlockNo = layout.maxBlockNo;

  // Lane range across all blocks → vertical extent. centerY places lane 0 in the middle.
  let minLane = 0;
  let maxLane = 0;
  for (const b of blocks) {
    if (b.lane < minLane) minLane = b.lane;
    if (b.lane > maxLane) maxLane = b.lane;
  }

  // Canvas size. Width spans the full block-height window; height spans the lane range. Both get
  // symmetric margins so node rects, edge stubs and text labels never clip.
  const span = maxBlockNo - minBlockNo + 1;
  const width = (span - 1) * cfg.spacing + cfg.marginX * 2 + cfg.nodeW;
  const laneCount = maxLane - minLane; // number of lane *steps* between extremes
  const height = laneCount * cfg.laneHeight + cfg.marginY * 2 + cfg.nodeH;
  // centerY is the y of lane 0. The topmost lane is maxLane (smallest y); offset from the top margin.
  const centerY = cfg.marginY + cfg.nodeH / 2 + maxLane * cfg.laneHeight;

  // Index by hash so edges can find their parent's coordinates.
  /** @type {Map<string, PlacedBlock>} */
  const byHash = new Map();
  for (const b of blocks) byHash.set(b.hash, b);

  const xOf = (b) => blockX(b.blockNo, minBlockNo, cfg.spacing, cfg.marginX) + cfg.nodeW / 2;
  const yOf = (b) => laneY(b.lane, centerY, cfg.laneHeight);

  // Edges first (drawn under the nodes), then nodes + labels on top.
  const edgeParts = [];
  const nodeParts = [];

  for (const b of blocks) {
    const cx = xOf(b);
    const cy = yOf(b);
    const parent = byHash.get(b.prevHash);

    if (parent) {
      const px = xOf(parent);
      const py = yOf(parent);
      if (parent.lane === b.lane) {
        // Same lane (on-spine or a straight strand segment): a plain horizontal line.
        edgeParts.push(
          `<line x1="${px.toFixed(1)}" y1="${py.toFixed(1)}" ` +
            `x2="${cx.toFixed(1)}" y2="${cy.toFixed(1)}" ` +
            `stroke="var(--line)" stroke-width="2" />`,
        );
      } else {
        // Lanes differ (a strand joining/leaving the spine): a short quadratic curve. The control
        // point sits horizontally midway, at the *child's* height, giving a clean S-free join.
        const mx = (px + cx) / 2;
        edgeParts.push(
          `<path d="M ${px.toFixed(1)} ${py.toFixed(1)} ` +
            `Q ${mx.toFixed(1)} ${cy.toFixed(1)} ${cx.toFixed(1)} ${cy.toFixed(1)}" ` +
            `fill="none" stroke="var(--line)" stroke-width="2" />`,
        );
      }
    } else if (b.prevHash) {
      // Dangling parent (prev_hash points off the window / to an unseen block): draw a short stub
      // entering from the left so the spine visibly "continues" off-screen. Never drop the block.
      const stubX = cx - cfg.spacing * 0.5;
      edgeParts.push(
        `<line x1="${stubX.toFixed(1)}" y1="${cy.toFixed(1)}" ` +
          `x2="${cx.toFixed(1)}" y2="${cy.toFixed(1)}" ` +
          `stroke="var(--line)" stroke-width="2" stroke-dasharray="3 3" />`,
      );
    }
  }

  for (const b of blocks) {
    const cx = xOf(b);
    const cy = yOf(b);
    const fill = colorForRole(b.role);
    const rx = cx - cfg.nodeW / 2;
    const ry = cy - cfg.nodeH / 2;

    // Fullness: the block is drawn as a faint capacity rect with a SOLID fill rising from the bottom,
    // height ∝ block_body_size / maxBlockBodySize — a fuel gauge per block. bodySize 0 (a sensor that
    // predates the capture, or genuinely an empty header) → solid, so old blocks render as before.
    const fullness = b.bodySize > 0 ? Math.min(1, b.bodySize / MAX_BLOCK_BODY) : 1;
    const fillH = cfg.nodeH * fullness;
    const fillY = ry + cfg.nodeH - fillH;

    // Tooltip: the facts, never an inferred verdict (plan §7). short hash, slot, height, sensors, fullness.
    const title =
      `${shortHash(b.hash)} · slot ${b.slot} · block ${b.blockNo} · ` +
      `${b.sensors} sensor${b.sensors === 1 ? "" : "s"}` +
      (b.pool ? ` · ${shortHash(b.pool)}` : "") +
      (b.bodySize > 0 ? ` · ${Math.round(fullness * 100)}% full` : "");

    // The block-number label, SLANTED (rotate -40° about its anchor, anchored at its end) so that
    // consecutive numbers tuck down-left and never overlap. It lives INSIDE the <g> so the FLIP
    // animator slides it together with the node (chain-stream.js moves the whole <g>).
    const labelY = ry + cfg.nodeH + 14;
    const label =
      `<text x="${cx.toFixed(1)}" y="${labelY.toFixed(1)}" text-anchor="end" ` +
      `transform="rotate(-40 ${cx.toFixed(1)} ${labelY.toFixed(1)})" fill="var(--dim)" ` +
      `font-family="ui-monospace,Menlo,monospace" font-size="11">${esc(b.blockNo)}</text>`;

    // The maker's identity ABOVE the block (inside the <g> so it slides with the node during a FLIP).
    // #2a: prefer the block's OWN window-resolved ticker (b.ticker); fall back to the legacy top-100 map
    // (tickerOf) only if the layout didn't carry one. A resolved ticker is drawn bold-accent. When the
    // producer can't be named (residual pool_dim under-coverage — item 3), we still draw the SHORT pool
    // id (dim) rather than nothing, so every producer in the hero is identifiable, never anonymously blank.
    const ticker = (b.ticker && String(b.ticker)) || (tickerOf ? tickerOf(b.pool) : "");
    const tickerLabel = ticker
      ? `<text x="${cx.toFixed(1)}" y="${(ry - 9).toFixed(1)}" text-anchor="middle" fill="var(--accent)" ` +
        `font-family="ui-monospace,Menlo,monospace" font-size="11" font-weight="600">${esc(ticker)}</text>`
      : b.pool
        ? `<text x="${cx.toFixed(1)}" y="${(ry - 9).toFixed(1)}" text-anchor="middle" fill="var(--dim)" ` +
          `font-family="ui-monospace,Menlo,monospace" font-size="10">${esc(shortHash(b.pool))}</text>`
        : "";

    // The node. <title> is a child element (SVG native tooltip). data-* carry identity (ADR-0026 deltas
    // address blocks by hash) AND the facts the click-to-expand detail reads without another fetch.
    nodeParts.push(
      `<g data-hash="${esc(b.hash)}" data-role="${esc(b.role)}" data-block-no="${esc(b.blockNo)}" ` +
        `data-slot="${esc(b.slot)}" data-pool="${esc(b.pool)}" data-sensors="${esc(b.sensors)}" ` +
        // #2a: the resolved producer attribution rides the node so the click-detail names the maker
        // straight from the layout — no window.__poolBy (top-100 panel) lookup.
        `data-ticker="${esc(b.ticker || "")}" data-pool-name="${esc(b.poolName || "")}" ` +
        `data-first-seen="${esc(b.firstSeenNs)}" data-prev="${esc(b.prevHash)}" data-body-size="${esc(b.bodySize)}">` +
        // capacity (faint) + fullness fill (solid, from the bottom)
        `<rect x="${rx.toFixed(1)}" y="${ry.toFixed(1)}" ` +
        `width="${cfg.nodeW}" height="${cfg.nodeH}" rx="3" fill="${fill}" opacity="0.28" />` +
        `<rect x="${rx.toFixed(1)}" y="${fillY.toFixed(1)}" ` +
        `width="${cfg.nodeW}" height="${fillH.toFixed(1)}" rx="2" fill="${fill}" />` +
        tickerLabel +
        label +
        `<title>${esc(title)}</title>` +
        `</g>`,
    );
  }

  return (
    `<svg xmlns="http://www.w3.org/2000/svg" ` +
    `viewBox="0 0 ${width.toFixed(0)} ${height.toFixed(0)}" ` +
    `role="img" aria-label="chain spine with fork strands, newest on the right">` +
    edgeParts.join("") +
    nodeParts.join("") +
    `</svg>`
  );
}
