// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Browser-native SSE stream client + FLIP animator for the bean-sentry live chain view
// (lode/plan/bean-sentry-live-chain-view.md §6, transport: lode/decisions/0026-observatory-streaming-transport.md).
//
// Two layers, kept apart so the hard part is testable without a DOM:
//   - planTransitions(prev, next, geom)  — PURE. Given two layouts and a SHARED coordinate baseline,
//     it computes, per block hash, where it moves FROM and TO (FLIP: First-Last-Invert-Play). New
//     hashes get enter:true (fromX/fromY = null); removed hashes come back as exit entries. The
//     output is deterministic (sorted by hash) so the reorg/tip-extend geometry can be unit-tested.
//   - connectChainStream(...)            — the IMPURE driver. Opens a WebSocket against the
//     ChainHubDO, renders `init`, and on each `update` plays the FLIP: it renders the NEXT layout
//     into the DOM, then for each surviving block seeds an INVERTED transform (the old→new delta) and
//     transitions it to zero, so the block visibly slides from its old position to its new one. The
//     reorg "track switch" (demoted centre→strand, promoted strand→centre) falls straight out of the
//     position change — no special case beyond a brief stroke flash so the swap reads.
//
// Plain ES module: public/ is served verbatim, so this loads via <script type="module"> with no build.

import { renderChainSvg, blockX, laneY } from "./chain-render.js";

/**
 * @typedef {import("../src/chain-types.ts").ChainLayout} ChainLayout
 * @typedef {import("../src/chain-types.ts").PlacedBlock} PlacedBlock
 * @typedef {import("../src/chain-types.ts").ChainDiff} ChainDiff
 */

// ── geometry baseline ──────────────────────────────────────────────────────────────────────────────

/**
 * The geometry the renderer uses (kept in sync with chain-render.js DEFAULTS). Only the subset the
 * FLIP needs is parameterised here; the rest (nodeW/H, marginY) does not affect a block's centre.
 */
export const GEOM_DEFAULTS = Object.freeze({
  spacing: 70,
  laneHeight: 56,
  marginX: 44,
  marginY: 60,
  nodeH: 24,
});

/**
 * Compute the SHARED coordinate baseline both frames must agree on. A block's x depends on the
 * window's `minBlockNo` and its y on `centerY` (the y of lane 0). For the FLIP to read correctly the
 * SAME origin must be used for the `from` (prev) and `to` (next) coordinates — otherwise a block that
 * did not actually move would appear to jump because the viewBox grew. We therefore derive centerY
 * from the UNION max-lane of prev+next (matching how renderChainSvg derives it from its own max-lane),
 * and pass `minBlockNo` per-layout so each block is placed against its own window position.
 *
 * @param {ChainLayout|null} prev
 * @param {ChainLayout} next
 * @returns {{ spacing:number, laneHeight:number, marginX:number, centerY:number }}
 */
export function baselineGeom(prev, next) {
  const cfg = GEOM_DEFAULTS;
  let maxLane = 0;
  for (const b of (prev?.blocks ?? [])) if (b.lane > maxLane) maxLane = b.lane;
  for (const b of (next?.blocks ?? [])) if (b.lane > maxLane) maxLane = b.lane;
  // Mirror renderChainSvg: centerY = marginY + nodeH/2 + maxLane*laneHeight.
  const centerY = cfg.marginY + cfg.nodeH / 2 + maxLane * cfg.laneHeight;
  return { spacing: cfg.spacing, laneHeight: cfg.laneHeight, marginX: cfg.marginX, centerY };
}

// ── the pure FLIP planner ───────────────────────────────────────────────────────────────────────────

/**
 * Plan the per-block moves between two layouts for a FLIP animation.
 *
 * For every block hash present in `next`: compute its TO position (toX/toY) from next's
 * blockNo+lane. If the hash also existed in `prev`, compute its FROM position (fromX/fromY) from
 * prev's blockNo+lane and mark enter:false; otherwise it is new — enter:true, fromX/fromY null.
 * For hashes in `prev` but gone from `next`, emit an exit:true entry (toX/toY null) for an optional
 * fade-out. The result is sorted by hash so it is deterministic and DOM-free testable.
 *
 * The reorg track-switch needs no special case: a demoted block's lane moved centre→strand and a
 * promoted block's strand→centre, so their toY values simply differ from their fromY (and swap).
 *
 * @param {ChainLayout|null} prev the previous layout (null on the very first frame ⇒ everything enters).
 * @param {ChainLayout} next the new authoritative layout.
 * @param {{ spacing:number, laneHeight:number, marginX:number, centerY:number }} geom shared baseline.
 * @returns {Array<{ hash:string, fromX:number|null, fromY:number|null, toX:number|null, toY:number|null, enter:boolean, exit:boolean }>}
 */
export function planTransitions(prev, next, geom) {
  const { spacing, laneHeight, marginX, centerY } = geom;
  const prevBlocks = prev && Array.isArray(prev.blocks) ? prev.blocks : [];
  const nextBlocks = next && Array.isArray(next.blocks) ? next.blocks : [];

  // Index both frames by hash for O(1) cross-lookup.
  /** @type {Map<string, PlacedBlock>} */
  const prevByHash = new Map();
  for (const b of prevBlocks) prevByHash.set(b.hash, b);
  /** @type {Map<string, PlacedBlock>} */
  const nextByHash = new Map();
  for (const b of nextBlocks) nextByHash.set(b.hash, b);

  // Each layout is placed against its OWN window origin (minBlockNo) but the SAME centerY/lane scale,
  // so a block whose blockNo→x mapping shifted (window slid) shows the shift, and a block that only
  // changed lane shows only the vertical move.
  const xOf = (b, minBlockNo) => blockX(b.blockNo, minBlockNo, spacing, marginX);
  const yOf = (b) => laneY(b.lane, centerY, laneHeight);

  const moves = [];

  // Every block that exists in `next` → a move (or an enter).
  for (const nb of nextBlocks) {
    const toX = xOf(nb, next.minBlockNo);
    const toY = yOf(nb);
    const pb = prevByHash.get(nb.hash);
    if (pb) {
      moves.push({
        hash: nb.hash,
        fromX: xOf(pb, prev.minBlockNo),
        fromY: yOf(pb),
        toX,
        toY,
        enter: false,
        exit: false,
      });
    } else {
      moves.push({ hash: nb.hash, fromX: null, fromY: null, toX, toY, enter: true, exit: false });
    }
  }

  // Blocks that were in `prev` but are gone from `next` → exit (optional fade-out).
  for (const pb of prevBlocks) {
    if (nextByHash.has(pb.hash)) continue;
    moves.push({
      hash: pb.hash,
      fromX: xOf(pb, prev.minBlockNo),
      fromY: yOf(pb),
      toX: null,
      toY: null,
      enter: false,
      exit: true,
    });
  }

  // Deterministic order → unit-testable.
  moves.sort((a, b) => (a.hash < b.hash ? -1 : a.hash > b.hash ? 1 : 0));
  return moves;
}

/**
 * Signature of the ChainLayout fields that affect renderChainSvg output. Same-tip updates can change
 * labels, lanes, roles, sensors, or fullness without changing `tip` or block count.
 *
 * @param {ChainLayout|null} layout
 * @returns {string}
 */
export function layoutRenderSignature(layout) {
  if (!layout) return "";
  const blocks = Array.isArray(layout.blocks) ? layout.blocks : [];
  return [
    layout.network ?? "",
    layout.tip ?? "",
    layout.minBlockNo ?? "",
    layout.maxBlockNo ?? "",
    ...blocks.map((b) => [
      b.hash ?? "",
      b.prevHash ?? "",
      b.slot ?? "",
      b.blockNo ?? "",
      b.pool ?? "",
      b.ticker ?? "", // #2a: a newly-resolved producer ticker is SVG-visible → must move the signature
      b.firstSeenNs ?? "",
      b.sensors ?? "",
      b.bodySize ?? "",
      b.lane ?? "",
      b.role ?? "",
    ].join("\x1f")),
  ].join("\x1e");
}

// ── the stream client / animator (browser-only) ──────────────────────────────────────────────────────

/** Default animation timings (CSS). Block slide is the marquee; opacity/highlight are quicker. */
const ANIM = Object.freeze({
  moveMs: 700, // block slide old→new (within the §6 ~0.6–0.8 s window)
  fadeMs: 500, // enter fade-in / exit fade-out
  flashMs: 900, // demoted/promoted stroke-flash so the reorg reads
  easing: "cubic-bezier(.4,0,.2,1)",
});

/**
 * Open the live chain SSE stream for one network and render+animate it into `mountEl`.
 *
 * Lifecycle:
 *   - `init`   → render the snapshot layout into mountEl.innerHTML, remember it (no animation).
 *   - `update` → FLIP to the new layout: render NEXT, seed inverted transforms for surviving blocks,
 *                play them to zero (slide), fade `enter` blocks in, and stroke-flash the blocks named
 *                in diff.demoted/diff.promoted so the track-switch reads.
 *   - `reset`  → clear the mount and forget the layout; the server follows with a fresh `init`.
 *   - The WebSocket reconnects on drop (and a watchdog forces one if the link goes quiet); the next
 *     `init` diff-animates against the retained last layout, so a reconnect is seamless.
 *
 * @param {string} apiBase e.g. "https://sentry-api.kalxas.com" (no trailing slash needed).
 * @param {string} network e.g. "preview".
 * @param {HTMLElement} mountEl the container the SVG is rendered into.
 * @param {{ onStatus?: (s:string, err?:boolean)=>void, onPanels?: (bundle:object)=>void,
 *   onPendingOrder?: (order:object)=>void }} [opts]
 *   `onPanels` receives the parsed aggregate-panel bundle from the DO's coarse `panels` event — so
 *   this ONE WebSocket carries both the chain stream and the rest of the observatory (the SPA can
 *   stop polling). `onPendingOrder` receives unsequenced mempool-order overlay events. Both are
 *   optional; omit them and the stream behaves exactly as before.
 * @returns {{ close: ()=>void }} a handle; `.close()` stops the stream.
 */
export function connectChainStream(apiBase, network, mountEl, opts = {}) {
  const onStatus = typeof opts.onStatus === "function" ? opts.onStatus : () => {};
  const onPanels = typeof opts.onPanels === "function" ? opts.onPanels : null;
  const onPendingOrder = typeof opts.onPendingOrder === "function" ? opts.onPendingOrder : null;
  const tickerOf = typeof opts.tickerOf === "function" ? opts.tickerOf : null; // pool → ticker (above blocks)
  // WebSocket (Hibernation) so the server can PUSH in real time: a WS survives DO eviction (it lives in
  // getWebSockets()), unlike an SSE writer — so the 2 s alarm poll's `update` reaches us as the block
  // lands, with NO client-side polling. (The DO persists its network so the alarm can poll post-eviction.)
  //
  // Dev override: the local observatory-dev.mjs server injects window.__OBSERVATORY_WS_BASE so the
  // SPA connects the WebSocket directly to prod (sentry-api.kalxas.com) rather than to localhost —
  // the /v1/stream endpoint is stealth-gate-exempt and does not need auth. In prod this property is
  // absent so the same-origin apiBase (the Worker host) is used unchanged.
  const wsBase = (typeof window !== "undefined" && window.__OBSERVATORY_WS_BASE) || apiBase;
  const wsUrl = wsBase.replace(/^http/, "ws") + "/v1/stream?network=" + encodeURIComponent(network);

  /** @type {ChainLayout|null} the last layout we rendered — the FLIP's `prev`. */
  let lastLayout = null;
  let lastRenderSignature = "";
  let firstRender = true;
  /** @type {WebSocket|null} */
  let ws = null;
  let pingTimer = null;
  let watchdog = null;
  let reconnectTimer = null;
  let closed = false;

  /** Keep the newest block (rightmost) in view — the chain renders at natural width and scrolls. */
  function scrollToNewest() {
    requestAnimationFrame(() => { mountEl.scrollLeft = mountEl.scrollWidth; });
  }

  /** Apply a layout: first one renders fresh; later ones diff-animate against what's on screen. */
  function applyLayout(layout, diff) {
    // Hold the viewport (#64): snap to the newest block ONLY when the user is already near the right edge
    // (following the tip). If they've scrolled back to inspect older blocks, a freshly-arrived block must
    // not yank them right — preserve scrollLeft (re-rendering innerHTML would otherwise reset it). New
    // blocks are appended on the right, so the older blocks under inspection stay at the same x.
    const following = isFollowingTip(mountEl.scrollWidth, mountEl.scrollLeft, mountEl.clientWidth);
    const keepLeft = mountEl.scrollLeft;
    const nextRenderSignature = layoutRenderSignature(layout);
    if (firstRender || !lastLayout) {
      mountEl.innerHTML = renderChainSvg(layout, { tickerOf });
      firstRender = false;
      lastRenderSignature = nextRenderSignature;
    } else if (nextRenderSignature !== lastRenderSignature) {
      // Something changed → smooth FLIP. (Skip a no-op so the panel doesn't flicker.)
      animateUpdate(mountEl, lastLayout, layout, diff || clientDiff(lastLayout, layout), tickerOf);
      lastRenderSignature = nextRenderSignature;
    }
    lastLayout = layout;
    if (following) scrollToNewest();
    else mountEl.scrollLeft = keepLeft;
    onStatus("live");
  }

  // The link is healthy while SOMETHING arrives (update / panels / pong) within the window; if it goes
  // quiet (a dropped socket the `close` event missed), force a reconnect so we never silently freeze.
  function kick() {
    clearTimeout(watchdog);
    watchdog = setTimeout(() => { try { if (ws) ws.close(); } catch { /* gone */ } }, 35_000);
  }

  function connect() {
    ws = new WebSocket(wsUrl);
    ws.addEventListener("open", () => {
      onStatus("live");
      kick();
      clearInterval(pingTimer);
      pingTimer = setInterval(() => { try { ws.send("ping"); } catch { /* gone */ } }, 20_000);
    });
    ws.addEventListener("message", (e) => {
      kick();
      dispatchChainStreamMessage(e.data, {
        onInit: (data) => applyLayout(data.layout, null),
        onUpdate: (data) => applyLayout(data.layout, data.diff || null),
        onPanels: onPanels ? (data) => onPanels(data) : undefined,
        onPendingOrder: onPendingOrder ? (data) => onPendingOrder(data) : undefined,
        onReset: () => { lastLayout = null; lastRenderSignature = ""; firstRender = true; },
      });
    });
    ws.addEventListener("close", () => {
      clearInterval(pingTimer);
      clearTimeout(watchdog);
      if (closed) return;
      onStatus("reconnecting…", true);
      reconnectTimer = setTimeout(connect, 1500); // reconnect on drop; diff-animates against lastLayout
    });
    ws.addEventListener("error", () => { try { if (ws) ws.close(); } catch { /* gone */ } });
  }

  connect();

  return {
    close() {
      closed = true;
      clearInterval(pingTimer);
      clearTimeout(watchdog);
      clearTimeout(reconnectTimer);
      try { if (ws) ws.close(); } catch { /* already closed */ }
    },
    /** Re-render the current layout (no animation) — used when the ticker map first arrives so the pool
     *  tickers appear immediately rather than waiting for the next pushed block. */
    rerender() {
      if (lastLayout) {
        const following = isFollowingTip(mountEl.scrollWidth, mountEl.scrollLeft, mountEl.clientWidth);
        const keepLeft = mountEl.scrollLeft;
        mountEl.innerHTML = renderChainSvg(lastLayout, { tickerOf });
        lastRenderSignature = layoutRenderSignature(lastLayout);
        if (following) scrollToNewest();
        else mountEl.scrollLeft = keepLeft;
      }
    },
  };
}

/**
 * Dispatch one ChainHub WebSocket payload to event-specific callbacks. Kept pure so stream-overlay
 * events such as `pending_order` can be regression-tested without a browser WebSocket.
 *
 * @param {string|unknown} raw
 * @param {{ onInit?: (data:object)=>void, onUpdate?: (data:object)=>void, onPanels?: (data:object)=>void,
 *   onPendingOrder?: (data:object)=>void, onReset?: ()=>void }} [handlers]
 * @returns {string|null} the event name if the frame was valid JSON with an `event`, otherwise null.
 */
export function dispatchChainStreamMessage(raw, handlers = {}) {
  let m;
  try { m = typeof raw === "string" ? JSON.parse(raw) : raw; } catch { return null; }
  if (!m || typeof m.event !== "string") return null;
  if (m.event === "init" && handlers.onInit) handlers.onInit(m.data);
  else if (m.event === "update" && handlers.onUpdate) handlers.onUpdate(m.data);
  else if (m.event === "panels" && handlers.onPanels) handlers.onPanels(m.data);
  else if (m.event === "pending_order" && handlers.onPendingOrder) handlers.onPendingOrder(m.data);
  else if (m.event === "reset" && handlers.onReset) handlers.onReset();
  return m.event;
}

/**
 * Is the chain scrolled to (near) the right edge — i.e. is the user following the tip? `slack` px of
 * tolerance so "basically at the end" still auto-follows new blocks. Pure → unit-testable without a DOM.
 * Used to decide whether a freshly-arrived block snaps to newest or holds the user's scroll position (#64).
 * @param {number} scrollWidth @param {number} scrollLeft @param {number} clientWidth @param {number} [slack]
 */
export function isFollowingTip(scrollWidth, scrollLeft, clientWidth, slack = 48) {
  return scrollWidth - scrollLeft - clientWidth <= slack;
}

/** A client-side ChainDiff (added/demoted/promoted) from two layouts — for the reorg flash on a refresh. */
function clientDiff(prev, next) {
  const prevHashes = new Set((prev && prev.blocks ? prev.blocks : []).map((b) => b.hash));
  const prevSpine = new Set(prev && prev.spine ? prev.spine : []);
  const nextSpine = new Set(next.spine || []);
  return {
    added: next.blocks.map((b) => b.hash).filter((h) => !prevHashes.has(h)),
    demoted: [...prevSpine].filter((h) => !nextSpine.has(h)),
    promoted: [...nextSpine].filter((h) => prevHashes.has(h) && !prevSpine.has(h)),
    settled: [],
  };
}


/**
 * Render `next` into the DOM and play the FLIP from `prev`. Splitting this out keeps connectChainStream
 * thin and makes the animation step a single, reviewable unit. Browser-only (touches the DOM + rAF).
 *
 * @param {HTMLElement} mountEl
 * @param {ChainLayout|null} prev
 * @param {ChainLayout} next
 * @param {ChainDiff} diff
 */
function animateUpdate(mountEl, prev, next, diff, tickerOf) {
  // 1. Plan the moves against a shared baseline (so unmoved blocks don't appear to jump).
  const geom = baselineGeom(prev, next);
  const moves = planTransitions(prev, next, geom);

  // 2. Render the NEXT (authoritative) layout. The DOM now shows every block at its TARGET position.
  mountEl.innerHTML = renderChainSvg(next, { tickerOf });

  // 3. Index the freshly-rendered <g data-hash> nodes for direct addressing.
  /** @type {Map<string, SVGGElement>} */
  const nodeByHash = new Map();
  for (const g of mountEl.querySelectorAll("g[data-hash]")) {
    nodeByHash.set(g.getAttribute("data-hash"), g);
  }

  const demoted = new Set(Array.isArray(diff.demoted) ? diff.demoted : []);
  const promoted = new Set(Array.isArray(diff.promoted) ? diff.promoted : []);

  // 4. INVERT: seed each surviving block at its OLD offset (delta from new→old) with transitions off,
  //    and each entering block at opacity 0. Done in one pass before any layout flush.
  for (const m of moves) {
    if (m.exit) continue; // exit nodes don't exist in the new DOM; nothing to seed
    const g = nodeByHash.get(m.hash);
    if (!g) continue;
    g.style.transition = "none";
    if (m.enter) {
      // New block: fade in from transparent at its target position.
      g.style.opacity = "0";
    } else {
      // Surviving block: place it where it WAS, so PLAY animates it to its true (zero) transform.
      const dx = (m.fromX ?? m.toX) - m.toX;
      const dy = (m.fromY ?? m.toY) - m.toY;
      g.style.transform = `translate(${dx}px, ${dy}px)`;
    }
    // Highlight the reorg participants with a brief stroke flash so the track-switch reads.
    if (demoted.has(m.hash) || promoted.has(m.hash)) {
      const rect = g.querySelector("rect");
      if (rect) {
        rect.style.transition = "none";
        rect.style.stroke = promoted.has(m.hash) ? "var(--accent)" : "var(--bad)";
        rect.style.strokeWidth = "3";
      }
    }
  }

  // 5. PLAY: on the next frame, turn transitions on and clear the inverted state → everything eases to
  //    its true position/opacity. A double rAF guarantees the inverted state has been committed first.
  requestAnimationFrame(() => {
    requestAnimationFrame(() => {
      for (const m of moves) {
        if (m.exit) continue;
        const g = nodeByHash.get(m.hash);
        if (!g) continue;
        g.style.transition =
          `transform ${ANIM.moveMs}ms ${ANIM.easing}, opacity ${ANIM.fadeMs}ms ${ANIM.easing}`;
        if (m.enter) {
          g.style.opacity = "1";
        } else {
          g.style.transform = "translate(0px, 0px)";
        }
        // Fade the highlight stroke back out after the move settles.
        if (demoted.has(m.hash) || promoted.has(m.hash)) {
          const rect = g.querySelector("rect");
          if (rect) {
            rect.style.transition = `stroke ${ANIM.flashMs}ms ${ANIM.easing}, stroke-width ${ANIM.flashMs}ms ${ANIM.easing}`;
            rect.style.stroke = "transparent";
            rect.style.strokeWidth = "0";
          }
        }
      }
    });
  });
}
