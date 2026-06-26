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

export function assetDisplayName(token) {
  const raw = String(token?.name || token?.policy || "?");
  if (/^[0-9a-fA-F]{32,}$/.test(raw)) return shortHash(raw, 7, 9);
  return raw.length > 30 ? shortHash(raw, 12, 8) : raw;
}

export function formatTokenLine(token) {
  return `${Number(token?.amount || 0).toLocaleString()}${NBSP}${assetDisplayName(token)}`;
}

export function formatOutputValueHtml(output, adaOf, esc = escapeHtml) {
  const lines = [`<span>${esc(adaOf(output?.coin || 0))}</span>`];
  for (const token of output?.tokens || []) {
    lines.push(`<span class="as">+ ${esc(formatTokenLine(token))}</span>`);
  }
  return `<span class="value-lines">${lines.join("")}</span>`;
}

export function dexEmptyMessage(network) {
  return `${network || "selected network"}: no DEX rows yet - waiting for the CNT/DEX ClickHouse export/load`;
}

export function cntEmptyMessage(network) {
  return `${network || "selected network"}: no token rows yet - waiting for the CNT/DEX ClickHouse export/load`;
}

function escapeHtml(s) {
  return String(s ?? "").replace(/[&<>]/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;" })[c]);
}
