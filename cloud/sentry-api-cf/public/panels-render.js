// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Pure DOM-writing layer for the aggregate observatory panels (diffusion, validation, mempool,
// sensor world-map, fork indicator). Imported by app.js; exposes renderPanels + the pending-order
// overlay helpers via window.* so the streaming driver (app.js) can call them on each snapshot.
//
// This module must load and execute before app.js (HTML document order guarantees that for
// <script type="module"> elements) because app.js calls window.renderPanels synchronously inside
// connectChainStream's onPanels callback the moment the first snapshot arrives.

import {
  escapeHtml,
  renderMempoolPanelHtml,
  shortHash,
  updatePendingOrderOverlay,
} from "./panel-format.js";

// fly region → [lat, lon] for the sensor world-map.
const REGIONS = { sjc:[37.3,-121.9], iad:[39,-77.5], fra:[50.1,8.7], ams:[52.4,4.9], lhr:[51.5,-0.1],
  sin:[1.4,103.8], syd:[-33.9,151.2], bom:[19.1,72.9], jnb:[-26.2,28], nrt:[35.7,139.7], gru:[-23.5,-46.6],
  yyz:[43.7,-79.4], lax:[34,-118.2], ord:[41.9,-87.6], cdg:[49,2.5], hkg:[22.3,114.2], scl:[-33.4,-70.6],
  dfw:[32.8,-96.8], sea:[47.6,-122.3], maa:[13,80.2], qro:[20.6,-100.4], otp:[44.5,26.1], waw:[52.2,21],
  den:[39.7,-104.9], atl:[33.6,-84.4], ewr:[40.7,-74.2], mad:[40.4,-3.7], phx:[33.4,-112] };
const short = (h) => shortHash(h);
const num = (n) => Number(n).toLocaleString();
// The shared escaper (panel-format.js) — escapes <>&"' so attacker-influenceable on-chain/DB
// strings (asset names, pool names, reject reasons, sensor ids) can never inject markup (H-3).
const esc = escapeHtml;
window.num = num; // the module script (selector) reuses it

function flashPanel(node) {
  const panel = node.closest(".panel");
  panel.classList.add("flash");
  setTimeout(() => panel.classList.remove("flash"), 500);
}

function rows(el, headers, data, cells) {
  const head = "<thead><tr>" + headers.map((h) => `<th>${h}</th>`).join("") + "</tr></thead>";
  const body = data.map((d) => "<tr>" + cells(d).join("") + "</tr>").join("");
  const node = document.getElementById(el);
  node.innerHTML = head + "<tbody>" + body + "</tbody>";
  flashPanel(node);
}

// A brief pulse of the top bar on each `panels` snapshot — a "fresh data landed" cue.
function pulseBar() {
  const bar = document.getElementById("bar");
  bar.style.transition = "none";
  bar.style.width = "0";
  requestAnimationFrame(() => {
    bar.style.transition = "width 600ms linear";
    bar.style.width = "100%";
  });
}

let latestMempool = [];
let pendingOrders = [];
let poolSignature = "";

// Rebuild window.__poolBy (pool_id → {ticker,pool_name}) from a panels bundle, returning whether it
// actually CHANGED. The chain block-detail reads this map to name a block's maker without a fetch; the
// responsiveness review only forces a chain re-render when the pool identity data moves, so a steady
// stream of otherwise-identical panel snapshots no longer thrashes the SVG.
function updatePoolMap(pools) {
  const rows = Array.isArray(pools) ? pools : [];
  const next = new Map(rows.filter((p) => p && p.pool_id).map((p) => [p.pool_id, p]));
  const sig = [...next.entries()]
    .map(([id, p]) => `${id}\x1f${p.ticker || ""}\x1f${p.pool_name || ""}`)
    .join("\x1e");
  const changed = sig !== poolSignature;
  poolSignature = sig;
  window.__poolBy = next;
  return changed;
}

function renderMempoolPanel(mem) {
  latestMempool = Array.isArray(mem) ? mem : [];
  const node = document.getElementById("mempool");
  node.innerHTML = renderMempoolPanelHtml(pendingOrders, latestMempool, { esc });
  if (pendingOrders.length || latestMempool.length) flashPanel(node);
}

function renderPendingOrder(order) {
  const next = updatePendingOrderOverlay(pendingOrders, order, window.__activeNetwork);
  if (next.length === pendingOrders.length && next.every((row, index) => row === pendingOrders[index])) return;
  pendingOrders = next;
  renderMempoolPanel(latestMempool);
}

window.renderPendingOrder = renderPendingOrder;
window.clearPendingOrders = () => {
  pendingOrders = [];
  latestMempool = [];
  renderMempoolPanel([]);
};

// Map of well-known protocol_minor values → implementation name labels (task #69). Minor 0 is
// cardano-node (the default when a block carries no custom minor). All other values are unknown
// unless registered here. Live-forward only until the historical backfill (#70) lands.
const NODE_IMPL_LABELS = new Map([
  [0, "cardano-node"],
  [67, "bean"],
  [69, "dingo"],
]);

function nodeImplLabel(minor) {
  return NODE_IMPL_LABELS.get(Number(minor)) ?? `minor ${minor}`;
}

// Render every aggregate panel from one stream bundle (DOM-writing only, no fetching). The bundle
// is the SELECTED network's (the per-network DO scopes it) except `networks`, which is the global
// overview that drives the selector. Keys: {networks, diffusion, validation, pools, sensors,
// doubleSpends, txValidation:{summary,rejects}, nodeImpl}. (Fork activity now lives in the hero chain.)
function renderPanels(data) {
  if (!data) return false;
  pulseBar();
  const val = data.validation || [], pools = data.pools || [], sensors = data.sensors || [];
  const diff = data.diffusion || [], ds = data.doubleSpends || [], txval = data.txValidation || null;
  // expose pool_id → {ticker,pool_name} so the chain block-detail can name the maker without a fetch;
  // poolChanged drives the caller's conditional chain re-render (responsiveness review).
  const poolChanged = updatePoolMap(pools);

  const d = (diff && diff[0]) || {};
  const adv = (ds || []).reduce((a, x) => a + Number(x.adversarial || 0), 0);
  const metrics = [
    { v: (d.p50_ms ?? "–") + "ms", l: "p50 spread" },
    { v: (d.p90_ms ?? "–") + "ms", l: "p90 spread" },
    { v: (d.p99_ms ?? "–") + "ms", l: "p99 spread" },
    { v: num(d.blocks ?? 0), l: "multi-sensor blocks" },
    { v: num(adv), l: "adversarial double-spends", bad: adv > 0 },
  ];
  document.getElementById("diffusion").innerHTML = metrics
    .map((m) => `<div><div class="v" style="${m.bad ? "color:var(--bad)" : ""}">${m.v}</div><div class="l">${m.l}</div></div>`)
    .join("");

  // Node-implementation fingerprint panel (#69): blocks by (network, protocol_major, protocol_minor).
  // Live-forward only — historical blocks show 0/0 until the backfill (#70) lands.
  rows("nodeimpl", ["network", "major", "minor", "implementation", "blocks"], data.nodeImpl || [],
    (r) => [
      `<td>${esc(r.network)}</td>`,
      `<td class="metric">${esc(String(r.protocol_major))}</td>`,
      `<td class="metric">${esc(String(r.protocol_minor))}</td>`,
      `<td>${esc(nodeImplLabel(r.protocol_minor))}</td>`,
      `<td class="metric tk">${num(r.blocks)}</td>`,
    ]);

  rows("validation", ["network", "blocks checked", "accepted", "double-spent", "unresolved"], val,
    (v) => [`<td>${esc(v.network)}</td>`, `<td class="metric">${num(v.blocks)}</td>`, `<td class="metric tk">${num(v.accepted)}</td>`, `<td class="metric ${Number(v.double_spent) > 0 ? "warnz" : ""}">${num(v.double_spent)}</td>`, `<td class="metric hash">${num(v.unresolved)}</td>`]);

  const tvSummary = (txval && txval.summary) || [];
  const tvRejects = (txval && txval.rejects) || [];
  // Categorize on the VALIDATOR's own authoritative reject_class (#74), not by parsing the reason
  // text: 'genuine' = all inputs resolved + a rule failed (a real would-reject we should surface);
  // anything else ('unresolved_input' = UTxO-lag, tx-expired / not-yet-valid against the later tip)
  // is expected noise. Text-parsing missed cases like "tx not yet valid"; the class never does.
  const flagged = tvRejects.filter((r) => r.reject_class === "genuine");
  const expected = tvRejects.length - flagged.length;
  const introHtml = `<div class="panel-note">Dry-runs captured transaction bodies against a later live UTxO tip. Lag/window rejects are expected; genuine rejects are the rows worth investigating.</div>`;
  const sumHtml = tvSummary.length
    ? `<div class="meta">` + tvSummary.map((s) => `${esc(s.network)}: <span class="tk">${num(s.accepts)}</span> would pass · ${num(s.rejects)} rejected in dry-run`).join(" &nbsp;·&nbsp; ") + `</div>`
    : `<span class="l">deep tx-validation not active yet - the dry-run validator (ADR-0025) isn't deployed, so there are no verdicts. This means "no producer yet", not "0 txs would be rejected".</span>`;
  const noteHtml = tvRejects.length
    ? `<div class="meta" style="margin-top:6px">${num(expected)} expected lag/window rejects (missing input at this tip, expired, or not-yet-valid) · ${flagged.length ? `<span style="color:var(--bad)">${flagged.length} genuine reject${flagged.length === 1 ? "" : "s"} flagged</span>` : `<span style="color:var(--accent)">0 genuine rejects flagged</span>`}</div>`
    : (tvSummary.length ? `<div class="meta" style="color:var(--accent)">0 rejects in the current sample</div>` : "");
  const rejHtml = flagged.length
    ? `<table><tbody>` + flagged.slice(0, 12).map((r) => `<tr><td>${esc(r.network)}</td><td class="hash">${esc(short(r.tx_id))}</td><td class="num">${num(r.tip_slot)}</td><td style="color:var(--bad)">${esc((r.reject_reason || "").slice(0, 80))}</td></tr>`).join("") + `</tbody></table>`
    : "";
  document.getElementById("txvalidation").innerHTML = introHtml + sumHtml + noteHtml + rejHtml;

  // observed-unconfirmed mempool (#61): recent txs the fleet saw, minus captured non-loser blocks.
  renderMempoolPanel(data.mempool || []);
  // (The pools "block production" + "capture fleet" tables were removed — low value. `pools` still
  // feeds window.__poolBy above for block-maker names; `sensors` still feeds the world-map dots below.)

  // sensor world-map: dots over the continents (same equirectangular projection as the SVG).
  const maxEv = Math.max(1, ...sensors.map((s) => Number(s.events)));
  document.getElementById("mapdots").innerHTML = sensors.map((s) => {
    const r = REGIONS[s.sensor_id];
    if (!r) return "";
    const x = ((r[1] + 180) / 360) * 100, y = ((90 - r[0]) / 180) * 100;
    const sz = 6 + Math.sqrt(Number(s.events) / maxEv) * 18;
    return `<div class="dot" style="left:${x}%;top:${y}%;width:${sz}px;height:${sz}px"></div><div class="lbl" style="left:${x}%;top:${y}%">${esc(s.sensor_id)}</div>`;
  }).join("") || `<span class="l" style="padding:12px;display:inline-block">no sensors</span>`;

  // forks indicator: orphaned (loser) tips in ~the last day — usually 0, which is the point.
  const fc = (data.forkCount && data.forkCount[0] && Number(data.forkCount[0].forks)) || 0;
  const fsEl = document.getElementById("forkstat");
  if (fsEl) { fsEl.textContent = "⑂ " + fc + " orphan" + (fc === 1 ? "" : "s") + " · 24h"; fsEl.classList.toggle("has", fc > 0); }

  document.getElementById("dot").classList.remove("err");
  document.getElementById("status").textContent = "live · " + new Date().toLocaleTimeString();
  return poolChanged;
}

window.renderPanels = renderPanels;
