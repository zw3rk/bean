// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Pure presentation helpers shared by the observatory SPA and its node:test coverage.

const NBSP = "\u00a0";

export function shortHash(h, head = 8, tail = 6) {
  const s = String(h || "");
  return s.length > head + tail + 3 ? s.slice(0, head) + "..." + s.slice(-tail) : s;
}

export function assetNameFromHex(hex) {
  const h = String(hex ?? "").toLowerCase();
  if (h.length === 0 || h.length % 2 !== 0 || !/^[0-9a-f]+$/.test(h)) return "";
  const bytes = [];
  for (let i = 0; i < h.length; i += 2) bytes.push(parseInt(h.slice(i, i + 2), 16));
  const displayBytes = trimDisplayEdges(nameWithoutCip67Label(bytes));
  if (displayBytes.length === 0) return "";
  for (const b of displayBytes) if (b < 0x20 || b > 0x7e) return rawAssetNameFallback(h);
  return displayBytes.map((b) => String.fromCharCode(b)).join("");
}

function nameWithoutCip67Label(bytes) {
  return cip67LabelOf(bytes) === undefined ? bytes : bytes.slice(4);
}

function trimDisplayEdges(bytes) {
  let start = 0;
  let end = bytes.length;
  while (start < end && isEdgeTrimByte(bytes[start])) start++;
  while (end > start && isEdgeTrimByte(bytes[end - 1])) end--;
  return start === 0 && end === bytes.length ? bytes : bytes.slice(start, end);
}

function isEdgeTrimByte(byte) {
  return byte <= 0x20 || byte === 0x7f;
}

function rawAssetNameFallback(hex) {
  const fallback = shortHash(hex, 7, 9);
  return fallback === hex && /^[0-9a-f]{6,16}$/.test(hex) ? "" : fallback;
}

function cip67LabelOf(bytes) {
  if (bytes.length < 4) return undefined;
  const packed = (((bytes[0] << 24) | (bytes[1] << 16) | (bytes[2] << 8) | bytes[3]) >>> 0);
  if ((packed >>> 28) !== 0 || (packed & 0x0f) !== 0) return undefined;
  const label = (packed >>> 12) & 0xffff;
  const checksum = (packed >>> 4) & 0xff;
  return checksum === cip67Crc8([label >>> 8, label & 0xff]) ? label : undefined;
}

function cip67Crc8(bytes) {
  let crc = 0;
  for (const b of bytes) {
    crc ^= b & 0xff;
    for (let i = 0; i < 8; i++) {
      crc = (crc & 0x80) !== 0 ? ((crc << 1) ^ 0x07) & 0xff : (crc << 1) & 0xff;
    }
  }
  return crc & 0xff;
}

export function assetIdLabel(asset) {
  const raw = String(asset ?? "");
  if (raw === "lovelace" || raw === "ada") return "ADA";
  const [policy, nameHex = ""] = raw.split(".", 2);
  if (/^[0-9a-f]+$/i.test(policy) && /^[0-9a-f]*$/i.test(nameHex)) {
    const name = assetNameFromHex(nameHex);
    return name || shortHash(policy, 7, 9);
  }
  return raw ? shortHash(raw, 12, 8) : "?";
}

export function pairDisplayLabel(pair) {
  const parts = String(pair ?? "").split("|");
  return parts.length === 2 ? `${assetIdLabel(parts[0])}/${assetIdLabel(parts[1])}` : assetIdLabel(pair);
}

export function dexPairKey(assetA, assetB) {
  const a = pairSide(assetA);
  const b = pairSide(assetB);
  return a <= b ? `${a}|${b}` : `${b}|${a}`;
}

function pairSide(asset) {
  const raw = String(asset ?? "");
  return raw === "lovelace" ? "ada" : raw;
}

export function cntTokenDisplayName(token) {
  const ticker = String(token?.ticker ?? "").trim();
  if (ticker) return ticker;
  const name = String(token?.name ?? "").trim();
  if (name) return name;
  const apiLabel = String(token?.label ?? token?.asset_name_label ?? "").trim();
  if (apiLabel) return apiLabel;
  const assetName = assetNameFromHex(token?.asset_name);
  if (assetName) return assetName;
  const fallback = String(token?.fingerprint || token?.policy_id || "?");
  return /^[0-9a-fA-F]{32,}$/.test(fallback) ? shortHash(fallback, 7, 9) : shortHash(fallback);
}

export function formatCntSupply(token) {
  const raw = integerString(token?.supply);
  if (!raw) return String(token?.supply ?? "");
  const rawDisplay = groupDigits(raw);
  const decimals = Number(token?.decimals ?? 0);
  if (!Number.isInteger(decimals) || decimals <= 0) return rawDisplay;
  const adjusted = decimalString(raw, decimals);
  return `${adjusted} (raw ${rawDisplay})`;
}

export function formatDexReserve(amount, asset, label) {
  const raw = integerString(amount);
  const side = String(label ?? "").trim() || assetIdLabel(asset);
  if (!raw) return String(amount ?? "");
  const display = isAdaAsset(asset) ? trimTrailingDecimalZeros(decimalString(raw, 6)) : groupDigits(raw);
  return `${display}${NBSP}${side}`;
}

function isAdaAsset(asset) {
  const raw = String(asset ?? "").toLowerCase();
  return raw === "lovelace" || raw === "ada";
}

function trimTrailingDecimalZeros(value) {
  return value.replace(/(\.\d*?)0+$/u, "$1").replace(/\.$/u, "");
}

function integerString(value) {
  const s = String(value ?? "").trim();
  return /^[0-9]+$/.test(s) ? s.replace(/^0+(?=\d)/, "") : "";
}

function decimalString(raw, decimals) {
  const padded = raw.padStart(decimals + 1, "0");
  const whole = padded.slice(0, -decimals);
  const frac = padded.slice(-decimals);
  return `${groupDigits(whole)}.${frac}`;
}

function groupDigits(raw) {
  return raw.replace(/\B(?=(\d{3})+(?!\d))/g, ",");
}

export function formatAge(lastSeen, nowMs = Date.now()) {
  if (!lastSeen) return "-";
  const seenMs = Date.parse(String(lastSeen));
  if (!Number.isFinite(seenMs)) return "-";
  const seconds = Math.max(0, Math.floor((nowMs - seenMs) / 1000));
  if (seconds < 60) return `${seconds}s ago`;
  const minutes = Math.floor(seconds / 60);
  if (minutes < 60) return `${minutes}m ago`;
  const hours = Math.floor(minutes / 60);
  if (hours < 48) return `${hours}h ago`;
  const days = Math.floor(hours / 24);
  return `${days}d ago`;
}

export function formatMempoolSize(row) {
  if (!hasMempoolBody(row)) return "-";
  const size = Number(row?.size_bytes ?? 0);
  return Number.isFinite(size) && size >= 0 ? `${Math.trunc(size).toLocaleString()} B` : "-";
}

export function formatMempoolBodyHtml(row) {
  return hasMempoolBody(row)
    ? `<span class="tk">body captured</span>`
    : `<span class="l">id only</span>`;
}

function hasMempoolBody(row) {
  return Number(row?.have_body ?? 0) !== 0;
}

export function assetDisplayName(token) {
  const raw = String(token?.name || token?.policy || "?");
  if (/^[0-9a-fA-F]{32,}$/.test(raw)) return shortHash(raw, 7, 9);
  return raw.length > 30 ? shortHash(raw, 12, 8) : raw;
}

export function formatTokenLine(token) {
  return `${Number(token?.amount || 0).toLocaleString()}${NBSP}${assetDisplayName(token)}`;
}

export function formatPendingOrderIntent(order) {
  const intent = order?.intent;
  if (!intent || !intent.offer || !intent.minimum_receive) return "order detected";
  const kind = intent.kind === "swap_exact_out" ? "swap exact out" : "swap exact in";
  const pool = intent.pool_id ? ` · pool ${shortHash(intent.pool_id, 7, 9)}` : "";
  return `${kind}: ${formatPendingOrderAmount(intent.offer)} -> min ${formatPendingOrderAmount(intent.minimum_receive)}${pool}`;
}

export function pendingOrderKey(order) {
  return `${order?.tx_id || "unknown"}#${Number(order?.output_index || 0)}`;
}

export function pendingOrderStatusClass(status) {
  return ["pending", "filled", "expired"].includes(String(status)) ? String(status) : "pending";
}

export function updatePendingOrderOverlay(orders, order, activeNetwork, nowIso = new Date().toISOString(), limit = 12) {
  const current = Array.isArray(orders) ? orders : [];
  if (!order || !order.tx_id) return current.slice(0, limit);
  if (order.network && activeNetwork && order.network !== activeNetwork) return current.slice(0, limit);
  const row = { ...order, last_seen: order.last_seen || nowIso };
  const key = pendingOrderKey(row);
  return [row, ...current.filter((existing) => pendingOrderKey(existing) !== key)].slice(0, limit);
}

export function renderMempoolPanelHtml(pendingOrders, mempoolRows, options = {}) {
  const esc = typeof options.esc === "function" ? options.esc : escapeHtml;
  const nowMs = options.nowMs ?? Date.now();
  const overlayLimit = Number.isInteger(options.overlayLimit) ? options.overlayLimit : 8;
  const overlays = (Array.isArray(pendingOrders) ? pendingOrders : []).slice(0, overlayLimit);
  const mempool = Array.isArray(mempoolRows) ? mempoolRows : [];
  if (!overlays.length && !mempool.length) {
    return `<tbody><tr><td class="l">no recently observed unconfirmed txs outside captured blocks</td></tr></tbody>`;
  }
  const head = "<thead><tr><th>tx id</th><th>last seen</th><th>size</th><th>sensors / DEX</th><th>body / order</th></tr></thead>";
  const orderRows = overlays.map(
    (order) =>
      `<tr><td class="hash">${esc(shortHash(order.tx_id))}#${Number(order.output_index)}</td>` +
      `<td>${formatAge(order.last_seen, nowMs)}</td><td class="num">-</td><td>${esc(order.dex)}</td>` +
      `<td><span class="kind ${pendingOrderStatusClass(order.status)}">${esc(order.status)}</span> ${esc(formatPendingOrderIntent(order))}</td></tr>`,
  );
  const memRows = mempool.map(
    (row) =>
      `<tr><td class="hash">${esc(shortHash(row.tx_id))}</td><td>${formatAge(row.last_seen, nowMs)}</td>` +
      `<td class="num">${formatMempoolSize(row)}</td><td class="num">${esc(row.sensors)}</td>` +
      `<td>${formatMempoolBodyHtml(row)}</td></tr>`,
  );
  return head + "<tbody>" + orderRows.concat(memRows).join("") + "</tbody>";
}

function formatPendingOrderAmount(amount) {
  const asset = String(amount?.asset ?? "");
  const raw = integerString(amount?.amount);
  if (asset === "lovelace" && raw) {
    return `${trimFraction(decimalString(raw, 6))} ₳`;
  }
  const qty = raw ? groupDigits(raw) : String(amount?.amount ?? "?");
  return `${qty} ${assetIdLabel(asset)}`;
}

export function formatDexOrderDetailHtml(row, esc = escapeHtml) {
  const ref = String(row?.order_ref ?? "").trim();
  if (!ref) return `<span class="l">aggregate pool delta</span>`;
  const inAsset = String(row?.asset_in_label || assetIdLabel(row?.asset_in));
  const outAsset = String(row?.asset_out_label || assetIdLabel(row?.asset_out));
  const fee = String(row?.order_fee_side ?? "").trim();
  const lines = [
    `<span>order ${esc(shortHash(ref, 12, 8))}</span>`,
    `<span class="as">gross ${esc(formatDexOrderAmount(row?.order_gross_input, inAsset))} -&gt; ${esc(formatDexOrderAmount(row?.order_gross_output, outAsset))}</span>`,
    `<span class="as">min ${esc(formatDexOrderAmount(row?.order_min_output, outAsset))}</span>`,
    `<span class="as">payout ${esc(formatDexOrderAmount(row?.order_payout, outAsset))}${fee ? ` · fee ${esc(fee)}` : ""}</span>`,
  ];
  return `<span class="value-lines">${lines.join("")}</span>`;
}

export function formatDexPoolFee(row) {
  const feeN = integerString(row?.fee_numerator);
  const feeD = integerString(row?.fee_denominator);
  const bidN = integerString(row?.bid_fee_numerator) || feeN;
  const bidD = integerString(row?.bid_fee_denominator) || feeD;
  const askN = integerString(row?.ask_fee_numerator) || feeN;
  const askD = integerString(row?.ask_fee_denominator) || feeD;
  if (!bidN || !bidD || !askN || !askD) return "-";
  if (bidN === askN && bidD === askD) return `${bidN}/${bidD}`;
  return `bid ${bidN}/${bidD} · ask ${askN}/${askD}`;
}

function formatDexOrderAmount(amount, assetLabel) {
  const raw = integerString(amount);
  const qty = raw ? groupDigits(raw) : String(amount ?? "?");
  return `${qty}${NBSP}${assetLabel || "?"}`;
}

function trimFraction(s) {
  return s.includes(".") ? s.replace(/0+$/, "").replace(/\.$/, "") : s;
}

export function formatOutputValueHtml(output, adaOf, esc = escapeHtml) {
  const lines = [`<span>${esc(adaOf(output?.coin || 0))}</span>`];
  for (const token of output?.tokens || []) {
    lines.push(`<span class="as">+ ${esc(formatTokenLine(token))}</span>`);
  }
  return `<span class="value-lines">${lines.join("")}</span>`;
}

/**
 * Compute decimal-adjusted spot prices for a DEX pair, both directions.
 * Mirrors the SQL formula in `dexPairsSql`:
 *   price_ab = (reserve_b / 10^dec_b) / (reserve_a / 10^dec_a)  — asset_b per unit of asset_a
 *   price_ba = inverse of price_ab                               — asset_a per unit of asset_b
 *
 * Returns { price_ab: 0, price_ba: 0 } when either reserve is zero to avoid dividing by zero.
 * `reserveA`/`reserveB` may be strings (as returned by the API's toString(UInt256)) or numbers.
 */
export function computeDexPrice(reserveA, decA, reserveB, decB) {
  const ra = Number(reserveA);
  const rb = Number(reserveB);
  if (!isFinite(ra) || !isFinite(rb) || ra <= 0 || rb <= 0) return { price_ab: 0, price_ba: 0 };
  // Decimal-adjusted amounts: divide raw reserves by 10^decimals for each side.
  const adjA = ra / Math.pow(10, decA);
  const adjB = rb / Math.pow(10, decB);
  if (adjA <= 0 || adjB <= 0) return { price_ab: 0, price_ba: 0 };
  return { price_ab: adjB / adjA, price_ba: adjA / adjB };
}

/**
 * Format a DEX spot price for display: 6 significant digits, exponential for extreme values.
 * Pass `approx = true` when the underlying decimal precision is unknown (price_approx=1 from the
 * API) — appends " *" so readers know the scaling may be off.
 *
 * Returns "-" for non-finite or non-positive inputs (zero reserve, null, NaN).
 */
export function formatDexPrice(price, approx = false) {
  const n = Number(price);
  if (!isFinite(n) || n <= 0) return "-";
  const suffix = approx ? " *" : "";
  // Very small or very large values: use exponential notation to avoid misleading 0.000000.
  if (n < 0.0001 || n >= 1e9) return n.toExponential(4) + suffix;
  // Normal range: 6 significant digits, strip trailing zeros.
  return parseFloat(n.toPrecision(6)).toString() + suffix;
}

export function dexCoverageMessage() {
  return "Public DEX rows currently include Minswap V1/V2, SundaeSwap V3, and WingRiders V2 constant-product rows. WingRiders stableswap and unproven variants are not claimed; MuesliSwap, GeniusYield, Splash/Spectrum, VyFinance, and Danogo/Dano Finance remain future decoder/backfill work.";
}

export function dexEmptyMessage(network) {
  return `${network || "selected network"}: no DEX rows yet - waiting for the CNT/DEX ClickHouse export/load`;
}

export function cntEmptyMessage(network) {
  return `${network || "selected network"}: no token rows yet - waiting for the CNT/DEX ClickHouse export/load`;
}

// Escape the five HTML-significant characters (H-3). Quotes (`"` and `'`) MATTER: a value routed into an
// attribute context (e.g. `title="${esc(x)}"`) can otherwise break out of the attribute even though
// `<`/`>`/`&` are handled. Escaping them in text contexts is harmless (renders identically). Exported so
// callers and tests share ONE definition rather than re-deriving a weaker inline one.
const HTML_ESCAPES = { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" };
export function escapeHtml(s) {
  return String(s ?? "").replace(/[&<>"']/g, (c) => HTML_ESCAPES[c]);
}
