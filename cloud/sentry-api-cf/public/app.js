// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Observable SPA entry point: network selector, single-stream connect, DEX/CNT panel loaders,
// and the block-detail / tx-detail expand interactions (lode/plan/bean-sentry-live-chain-view.md,
// ADR-0026). Loaded after panels-render.js (HTML document order) so window.renderPanels is already
// set when connect() triggers the first onPanels callback.

import { connectChainStream } from "./chain-stream.js";
import {
  assetIdLabel,
  cntEmptyMessage,
  cntTokenDisplayName,
  dexCoverageMessage,
  dexEmptyMessage,
  dexPairKey,
  formatCntSupply,
  formatDexOrderDetailHtml,
  formatDexPoolFee,
  formatDexPrice,
  formatDexReserve,
  formatOutputValueHtml,
  escapeHtml,
  pairDisplayLabel,
} from "./panel-format.js";

// Same-origin: the SPA is served from the same Worker that serves the API (routes sentry.kalxas.com +
// sentry-api.kalxas.com, /v1 by path). Using the page's own origin (rather than a hard-coded
// sentry-api.kalxas.com) keeps fetches + the WS same-origin, so the browser carries the private-beta
// HTTP Basic credentials (kalxas:beta) it stored for this host onto the /v1 calls (cross-origin would
// drop them, breaking the SPA under the stealth gate). CSP connect-src already allows 'self'.
const API = location.origin;
// Shared HTML escaper (escapes <>&"') — every attacker-influenceable on-chain/DB string rendered
// via innerHTML in this module (block-detail, tx-detail) MUST go through it (H-3).
const esc = escapeHtml;
const netselEl = document.getElementById("netsel");
const statusEl = document.getElementById("chain-status");
const chainEl = document.getElementById("chain");
const dexCoverageEl = document.getElementById("dexcoverage");
if (dexCoverageEl) dexCoverageEl.textContent = dexCoverageMessage();
let net = "mainnet"; // default network on load; corrected to a live one if mainnet is ever absent
let handle = null;
let dexLoadController = null; // aborts the in-flight DEX/CNT load when the network switches (review)
let dexLoadSeq = 0; // monotonic load id so a late response for a stale network can't paint over a newer one
window.__activeNetwork = net;

/** Render the selector chips from the global `networks` overview; highlight the active one. */
const NET_ORDER = { preview: 0, preprod: 1, mainnet: 2 }; // fixed left→right order
function renderNetsel(networks) {
  const list = (networks || []).slice().sort(
    (a, b) => (NET_ORDER[a.network] ?? 99) - (NET_ORDER[b.network] ?? 99) || a.network.localeCompare(b.network));
  if (list.length && !list.some((n) => n.network === net)) {
    net = list[0].network; // pick a live one
    window.__activeNetwork = net;
  }
  netselEl.innerHTML = list
    .map((n) => `<button class="chip${n.network === net ? " on" : ""}" data-net="${esc(n.network)}">${esc(n.network)}<span class="c">${window.num(n.events)}</span></button>`)
    .join("");
  netselEl.querySelectorAll(".chip").forEach((b) => { b.onclick = () => switchNetwork(b.dataset.net); });
}

function switchNetwork(n) {
  if (!n || n === net) return;
  net = n;
  window.__activeNetwork = net;
  if (window.clearPendingOrders) window.clearPendingOrders();
  netselEl.querySelectorAll(".chip").forEach((b) => b.classList.toggle("on", b.dataset.net === net));
  chainEl.innerHTML = `<span class="l">switching to ${net}…</span>`;
  document.getElementById("blockdetail").hidden = true;
  if (handle) handle.close();
  connect();
}

function connect() {
  window.__activeNetwork = net;
  handle = connectChainStream(API, net, chainEl, {
    onStatus(s, err) { statusEl.textContent = net + " · " + s; statusEl.classList.toggle("err", !!err); },
    // renderPanels populates window.__poolBy and returns whether pool identity changed; only rerender the
    // chain when it did, so a steady stream of identical panel snapshots doesn't thrash the SVG (review).
    onPanels(bundle) {
      renderNetsel(bundle.networks);
      if (window.renderPanels(bundle) && handle) handle.rerender();
    },
    onPendingOrder(order) { if (window.renderPendingOrder) window.renderPendingOrder(order); },
    // #2a: the ticker rides each block now (b.ticker from the chain-window query). This top-100 map
    // (window.__poolBy) is only a LEGACY fallback the renderer consults when a block carries no ticker
    // of its own (e.g. a just-pushed header before the next poll reconciles it from ClickHouse).
    tickerOf: (pool) => ((window.__poolBy && window.__poolBy.get(pool)) || {}).ticker || "",
  });
  loadDex(net); // DEX/CNT panels: direct fetch, refreshed on every (re)connect / network switch
}

// ── click a block → expand its details ───────────────────────────────────────────────────────
// Each block <g> carries data-* (chain-render.js). #2a: the maker's ticker/pool_name ride the block
// itself (data-ticker/data-pool-name, resolved in the chain-window query), so labeling no longer
// depends on the top-100 /v1/pools panel (window.__poolBy) — a producer outside the top 100 is named.
// window.__poolBy is kept only as a last-resort fallback for a just-pushed block not yet reconciled.
// The sensors capture HEADERS, so we surface header-level facts (no body).
const detailEl = document.getElementById("blockdetail");
const shortH = (h) => (h && h.length > 16 ? h.slice(0, 10) + "…" + h.slice(-8) : h || "—");
function showBlock(g) {
  const d = g.dataset;
  const pool = d.pool || "";
  // Prefer the block's OWN resolved attribution; fall back to the legacy top-100 map only if absent.
  const fallback = (window.__poolBy && window.__poolBy.get(pool)) || null;
  const ticker = d.ticker || (fallback && fallback.ticker) || "";
  const poolName = d.poolName || (fallback && fallback.pool_name) || "";
  const maker = ticker
    ? `<span class="tk">${esc(ticker)}</span>${poolName ? " · " + esc(poolName) : ""}`
    : (pool ? `<span class="hash">${esc(shortH(pool))}</span>` : "—");
  const ns = d.firstSeen && /^\d+$/.test(d.firstSeen) ? Number(BigInt(d.firstSeen) / 1000000n) : null;
  const seen = ns ? new Date(ns).toLocaleTimeString() : "—";
  const role = d.role || "undecided";
  const roleLabel = role === "spine" ? "on the spine" : role === "loser" ? "orphaned (off-spine)"
    : role === "winner" ? "fork winner" : "unsettled";
  detailEl.innerHTML =
    `<div class="bd-head"><span class="n">block ${Number(d.blockNo).toLocaleString()}</span>` +
    `<span class="role ${role}">${roleLabel}</span>` +
    `<button class="bd-close" title="close" aria-label="close">×</button></div>` +
    `<div class="grid">` +
    `<span class="k">slot</span><span class="v">${Number(d.slot).toLocaleString()}</span>` +
    `<span class="k">made by</span><span class="v tk">${maker}</span>` +
    `<span class="k">issuer key</span><span class="v">${esc(pool) || "—"}</span>` +
    `<span class="k">sensors saw it</span><span class="v">${esc(d.sensors)}</span>` +
    `<span class="k">first seen</span><span class="v">${seen}</span>` +
    `<span class="k">hash</span><span class="v">${esc(d.hash)}</span>` +
    `<span class="k">prev hash</span><span class="v">${esc(d.prev) || "—"}</span>` +
    `</div>` +
    `<div id="bd-contents" class="bd-contents"><span class="l">loading contents…</span></div>`;
  detailEl.hidden = false;
  detailEl.querySelector(".bd-close").onclick = () => { detailEl.hidden = true; };
  loadContents(d.hash); // fetch the body from the coordinator + show fullness + the tx list
}
chainEl.addEventListener("click", (e) => {
  const g = e.target.closest("g[data-hash]");
  if (g) showBlock(g);
});

// Look INSIDE the block: ask the API to fetch + decode the raw body (coordinator/R2). Shows the
// fullness (body size ÷ max block size) and the tx list (in → out + fee). Header-only sensors mean
// a body may not have been captured → say so gracefully.
const MAX_BLOCK_BODY = 90112; // protocol maxBlockBodySize (~88 KB)
async function loadContents(hash) {
  const el = document.getElementById("bd-contents");
  if (!el) return;
  el.innerHTML = `<span class="l">loading contents…</span>`;
  try {
    const r = await fetch(API + "/v1/block-contents?network=" + encodeURIComponent(net) + "&hash=" + hash);
    const j = await r.json();
    if (!j || j.available === false) { el.innerHTML = `<span class="l">block body not captured by the sentry fleet</span>`; return; }
    if (!j.decoded) { el.innerHTML = `<span class="l">body stored (${(j.sizeBytes / 1024).toFixed(1)} KB) but not decodable</span>`; return; }
    const full = Math.min(100, Math.round((j.bodySize / MAX_BLOCK_BODY) * 100));
    const totalFee = (j.txs || []).reduce((a, t) => a + Number(t.fee || 0), 0);
    // Witness "peek": scripts (native+plutus), datums, redeemers per tx — a tx with any is a script tx.
    const wit = (t) => {
      const scripts = (Number(t.plutusScripts) || 0) + (Number(t.nativeScripts) || 0);
      const parts = [];
      if (scripts) parts.push(`${scripts} script${scripts > 1 ? "s" : ""}`);
      if (Number(t.datums)) parts.push(`${t.datums} datum${t.datums > 1 ? "s" : ""}`);
      if (Number(t.redeemers)) parts.push(`${t.redeemers} redeemer${t.redeemers > 1 ? "s" : ""}`);
      return parts.length ? `<span class="wit">⚙ ${parts.join(" · ")}</span>` : "";
    };
    const fmtSize = (b) => (b >= 1024 ? (b / 1024).toFixed(1) + " KB" : (b || 0) + " B");
    const scriptTxs = (j.txs || []).filter((t) => wit(t)).length;
    const head =
      `<div class="bd-full"><div class="lbl">${j.txCount} tx${scriptTxs ? ` · ${scriptTxs} script tx${scriptTxs > 1 ? "s" : ""}` : ""} · ${(j.bodySize / 1024).toFixed(1)} / ${(MAX_BLOCK_BODY / 1024).toFixed(0)} KB · ${full}% full · ${(totalFee / 1e6).toFixed(2)} ₳ fees</div>` +
      `<div class="bar"><span style="width:${full}%"></span></div></div>`;
    const txs = (j.txs || []).length
      ? `<div class="bd-txs">` + j.txs.map((t, i) =>
          `<div class="bd-txrow" data-tx="${i}"><div class="bd-tx"><span class="x">▸</span><span class="i">tx ${i}</span><span class="io">${t.inputs} in → ${t.outputs} out</span>${wit(t)}<span class="sz">${fmtSize(t.sizeBytes)}</span><span class="fee">${(t.fee / 1e6).toFixed(2)} ₳</span></div><div class="bd-tx-detail" hidden></div></div>`).join("") + `</div>`
      : `<div class="l" style="margin-top:8px">empty block — 0 transactions</div>`;
    el.innerHTML = head + txs;
    wireTxExpand(el, hash);
  } catch {
    el.innerHTML = `<span class="l">contents unavailable</span>`;
  }
}

// Expand a tx row → fetch + show its deep detail (output addr→value flows, input refs, redeemers).
const PURPOSE = ["spend", "mint", "cert", "reward", "vote", "propose"];
const adaOf = (c) => (Number(c) / 1e6).toFixed(6).replace(/\.?0+$/, "") + " ₳";
const shortAddr = (a) => (a && a.length > 30 ? a.slice(0, 20) + "…" + a.slice(-8) : a || "—");
function renderTxDetail(d) {
  if (!d || d.decoded === false) return `<div class="l">tx detail unavailable for this block</div>`;
  const outs = (d.outs || []).map((o) => {
    return `<div class="dr"><span class="da">${esc(shortAddr(o.addr))}</span><span class="dv">${formatOutputValueHtml(o, adaOf)}</span></div>`;
  }).join("");
  // t.name is an attacker-chosen asset name (a token can be minted as e.g. `<img src=x onerror=…>`) —
  // MUST be escaped before it reaches innerHTML (H-3).
  const mint = (d.mint || []).map((t) =>
    `<div class="dr"><span class="da">${esc(t.name || t.policy.slice(0, 10) + "…")}</span><span class="dv" style="${t.amount < 0 ? "color:var(--bad)" : "color:var(--warn)"}">${t.amount > 0 ? "+" : ""}${Number(t.amount).toLocaleString()}</span></div>`).join("");
  const reds = (d.reds || []).map((r) =>
    `<div class="dr"><span class="da">⚙ ${PURPOSE[r.purpose] || ("tag " + r.purpose)} #${r.index}${r.action >= 0 ? ` · action ${r.action}` : ""}</span><span class="dv">${(r.mem / 1e6).toFixed(2)}M mem · ${(r.cpu / 1e9).toFixed(2)}B cpu</span></div>`).join("");
  const ins = (d.ins || []).map((r) => `<div class="dr"><span class="da hash">${esc(r)}</span></div>`).join("");
  const scriptLabel = (s) => {
    const known = window.__scriptRegistry && window.__scriptRegistry[s.hash]; // #73 registry lookup
    return `${esc(s.type)}${known ? ` <span class="tk">${esc(known)}</span>` : ""} <span class="hash">${esc(s.hash.slice(0, 12))}…${esc(s.hash.slice(-6))}</span>`;
  };
  const scripts = (d.scripts || []).map((s) =>
    `<div class="dr"><span class="da">${scriptLabel(s)}</span><span class="dv">${s.size} B</span></div>`).join("");
  return (outs ? `<div class="ds"><div class="dl">outputs — recipient → value (+ tokens)</div>${outs}</div>` : "") +
    (mint ? `<div class="ds"><div class="dl">mint / burn</div>${mint}</div>` : "") +
    (reds ? `<div class="ds"><div class="dl">redeemers — purpose #target · action + exec budget</div>${reds}</div>` : "") +
    (scripts ? `<div class="ds"><div class="dl">scripts — type · hash (on-chain id) · size</div>${scripts}</div>` : "") +
    (ins ? `<div class="ds"><div class="dl">inputs — refs only (amounts live in the spent UTxOs)</div>${ins}</div>` : "") +
    (!outs && !mint && !ins && !reds && !scripts ? `<div class="l">no decodable detail</div>` : "");
}
function wireTxExpand(container, hash) {
  container.querySelectorAll(".bd-txrow").forEach((row) => {
    const headEl = row.querySelector(".bd-tx");
    const det = row.querySelector(".bd-tx-detail");
    const caret = row.querySelector(".x");
    headEl.onclick = async () => {
      if (!det.hidden) { det.hidden = true; caret.textContent = "▸"; return; }
      det.hidden = false; caret.textContent = "▾";
      if (det.dataset.loaded) return;
      det.dataset.loaded = "1";
      det.innerHTML = `<div class="l">loading…</div>`;
      try {
        const r = await fetch(API + "/v1/tx-detail?network=" + encodeURIComponent(net) + "&hash=" + hash + "&tx=" + row.dataset.tx);
        det.innerHTML = renderTxDetail(await r.json());
      } catch { det.innerHTML = `<div class="l">tx detail unavailable</div>`; }
    };
  });
}

// Load our own known-script registry (#73): window.__scriptRegistry maps an observed script hash to
// its curated human label, so the tx-detail panel names recognized contracts. The registry is built
// from observation (the cron) and labels are curated by us — not pulled from an external API.
// Refreshed every 5 min; absence just means no labels (the hashes still show).
async function loadScriptRegistry() {
  try {
    const rows = await (await fetch(API + "/v1/scripts")).json();
    const reg = {};
    for (const s of rows) if (s.label) reg[s.hash] = s.label;
    window.__scriptRegistry = reg;
  } catch {
    /* registry labels are an enhancement — never block the UI on them */
  }
}
loadScriptRegistry();
setInterval(loadScriptRegistry, 300000);

// DEX pools + top tokens (CNT) for the selected network — direct fetch over /v1/dex + /v1/cnt.
// Responsiveness review: aborts any in-flight load on a network switch and runs the three panel fetches
// concurrently (Promise.allSettled), with a stale-guard so a late response for an old network can never
// paint over a newer one. Strings still route through the shared `esc` (escapeHtml, <>&"') — the review's
// inline weak escaper is intentionally NOT reintroduced here.
async function loadDex(n) {
  if (dexLoadController) dexLoadController.abort();
  const controller = new AbortController();
  dexLoadController = controller;
  const seq = ++dexLoadSeq;
  const signal = controller.signal;
  const stale = () => signal.aborted || seq !== dexLoadSeq || n !== net;
  const getJson = async (path) => {
    const r = await fetch(API + path, { signal });
    if (!r.ok) throw new Error("HTTP " + r.status);
    return r.json();
  };
  const sideName = (raw, label) => label || assetIdLabel(raw);
  const sideLabel = (raw, label) => esc(sideName(raw, label));
  const grouped = (s) => String(s ?? "").replace(/\B(?=(\d{3})+(?!\d))/g, ",");
  const tradeAmount = (amount, raw, label) => `${grouped(amount)} ${sideName(raw, label)}`;
  const fill = (id, rows, empty) => {
    if (stale()) return;
    const el = document.getElementById(id);
    if (el) el.innerHTML = "<tbody>" + (rows || `<tr><td>${empty}</td></tr>`) + "</tbody>";
  };
  const networkParam = encodeURIComponent(n);
  const reportUnavailable = (id) => (err) => {
    if (!stale() && err?.name !== "AbortError") fill(id, "", "unavailable");
  };
  const poolsJob = async () => {
    const pools = await getJson("/v1/dex/pools?network=" + networkParam);
    fill(
      "dexpools",
      (Array.isArray(pools) ? pools : []).slice(0, 25).map((p) =>
        `<tr><td>${esc(p.dex)}</td><td>${sideLabel(p.asset_a, p.asset_a_label)}/${sideLabel(p.asset_b, p.asset_b_label)}</td>` +
        `<td style="text-align:right">${esc(formatDexReserve(p.reserve_a, p.asset_a, p.asset_a_label))}</td>` +
        `<td style="text-align:right">${esc(formatDexReserve(p.reserve_b, p.asset_b, p.asset_b_label))}</td>` +
        `<td style="text-align:right">${esc(formatDexPoolFee(p))}</td></tr>`).join(""),
      dexEmptyMessage(n));
  };
  // Pairs — Volume & Price: fetch /v1/dex/pairs (reserves + computed spot prices) and
  // /v1/dex/volume (7-day ADA volume per pair) concurrently, then join them by canonical pair key.
  const pairsVolJob = async () => {
    const [pairs, volumes] = await Promise.all([
      getJson("/v1/dex/pairs?network=" + networkParam),
      getJson("/v1/dex/volume?network=" + networkParam),
    ]);
    // Build a lookup from canonical pair key → volume row for the merge.
    const volByPair = new Map(
      (Array.isArray(volumes) ? volumes : []).map((v) => [String(v.pair ?? ""), v]),
    );
    fill(
      "dexpairvol",
      (Array.isArray(pairs) ? pairs : []).slice(0, 25).map((p) => {
        // The volume table uses the canonical sorted pair key (non-ADA asset first).
        const pk = dexPairKey(p.asset_a, p.asset_b);
        const vol = volByPair.get(pk);
        const adaVol = vol ? Number(vol.ada_volume) / 1e6 : null;
        const volStr = adaVol !== null
          ? adaVol.toLocaleString(undefined, { maximumFractionDigits: 0 }) + " ₳"
          : "-";
        // Prices come pre-computed from the API (decimal-adjusted via cnt_asset JOIN in SQL).
        // price_approx=1 means at least one side used 0 decimals as a fallback (unknown token).
        const approx = Number(p.price_approx) === 1;
        const priceFwd = formatDexPrice(p.price_ab, approx);
        const priceBck = formatDexPrice(p.price_ba, approx);
        const label = esc(p.pair_label || `${sideName(p.asset_a, p.asset_a_label)}/${sideName(p.asset_b, p.asset_b_label)}`);
        return `<tr><td>${label}</td>` +
               `<td style="text-align:right">${esc(volStr)}</td>` +
               `<td style="text-align:right">${esc(priceFwd)}</td>` +
               `<td style="text-align:right">${esc(priceBck)}</td></tr>`;
      }).join(""),
      dexEmptyMessage(n),
    );
  };

  const tradesJob = async () => {
    const pairs = await getJson("/v1/dex/pairs?network=" + networkParam);
    const top = Array.isArray(pairs) ? pairs[0] : null;
    if (!top) {
      fill("dextrades", "", dexEmptyMessage(n));
      return;
    }
    const pair = dexPairKey(top.asset_a, top.asset_b);
    const trades = await getJson("/v1/dex/trades?network=" + networkParam + "&pair=" + encodeURIComponent(pair) + "&limit=12");
    const pairLabel = esc(top.pair_label || `${sideName(top.asset_a, top.asset_a_label)}/${sideName(top.asset_b, top.asset_b_label)}`);
    fill(
      "dextrades",
      (Array.isArray(trades) ? trades : []).map((t) =>
        `<tr><td>${esc(t.dex)}</td><td>${esc(t.pair_label || pairDisplayLabel(t.pair) || pairLabel)}</td>` +
        `<td style="text-align:right">${esc(tradeAmount(t.amount_in, t.asset_in, t.asset_in_label))}</td>` +
        `<td style="text-align:right">${esc(tradeAmount(t.amount_out, t.asset_out, t.asset_out_label))}</td>` +
        `<td>${formatDexOrderDetailHtml(t, esc)}</td></tr>`).join(""),
      `${n}: no trade rows yet for ${pairLabel}`);
  };
  const tokensJob = async () => {
    const toks = await getJson("/v1/cnt/tokens?network=" + networkParam);
    fill(
      "cnttokens",
      (Array.isArray(toks) ? toks : []).slice(0, 25).map((t) =>
        `<tr><td>${esc(cntTokenDisplayName(t))}</td>` +
        `<td style="text-align:right">${esc(t.holder_count)}</td><td style="text-align:right">${esc(formatCntSupply(t))}</td></tr>`).join(""),
      cntEmptyMessage(n));
  };
  await Promise.allSettled([
    poolsJob().catch(reportUnavailable("dexpools")),
    pairsVolJob().catch(reportUnavailable("dexpairvol")),
    tradesJob().catch(reportUnavailable("dextrades")),
    tokensJob().catch(reportUnavailable("cnttokens")),
  ]);
}

connect();
