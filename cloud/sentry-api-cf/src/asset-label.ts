// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Presentation labels for Cardano native assets returned by the public API. These are deliberately
// additive: the API keeps raw policy/name/fingerprint fields for callers that need exact identity.

type Row = Record<string, unknown>;

export function shortHash(h: unknown, head = 8, tail = 6): string {
  const s = String(h ?? "");
  return s.length > head + tail + 3 ? s.slice(0, head) + "..." + s.slice(-tail) : s;
}

export function assetNameFromHex(hex: unknown): string {
  const h = String(hex ?? "").toLowerCase();
  if (h.length === 0 || h.length % 2 !== 0 || !/^[0-9a-f]+$/.test(h)) return "";
  const bytes: number[] = [];
  for (let i = 0; i < h.length; i += 2) bytes.push(parseInt(h.slice(i, i + 2), 16));
  for (const b of bytes) if (b < 0x20 || b > 0x7e) return shortHash(h, 7, 9);
  return bytes.map((b) => String.fromCharCode(b)).join("");
}

export function assetIdLabel(asset: unknown): string {
  const raw = String(asset ?? "");
  if (raw === "lovelace" || raw === "ada") return "ADA";
  const [policy, nameHex = ""] = raw.split(".", 2);
  if (/^[0-9a-f]+$/i.test(policy) && /^[0-9a-f]*$/i.test(nameHex)) {
    const name = assetNameFromHex(nameHex);
    return name || shortHash(policy, 7, 9);
  }
  return raw ? shortHash(raw, 12, 8) : "?";
}

export function pairLabel(pair: unknown): string {
  const parts = String(pair ?? "").split("|");
  return parts.length === 2 ? `${assetIdLabel(parts[0])}/${assetIdLabel(parts[1])}` : assetIdLabel(pair);
}

export function cntTokenLabel(row: Row): string {
  const ticker = nonEmpty(row.ticker);
  if (ticker) return ticker;
  const name = nonEmpty(row.name);
  if (name) return name;
  const assetName = assetNameFromHex(row.asset_name);
  if (assetName) return assetName;
  const fingerprint = nonEmpty(row.fingerprint);
  if (fingerprint) return fingerprint;
  const policy = nonEmpty(row.policy_id);
  return policy ? shortHash(policy, 7, 9) : "?";
}

export function enrichDexRows(rows: unknown): unknown {
  return Array.isArray(rows) ? rows.map(enrichDexRow) : rows;
}

export function enrichCntRows(rows: unknown): unknown {
  return Array.isArray(rows) ? rows.map(enrichCntRow) : rows;
}

function enrichDexRow(row: unknown): unknown {
  if (!isRow(row)) return row;
  const out: Row = { ...row };
  if ("asset_a" in row) out.asset_a_label = assetIdLabel(row.asset_a);
  if ("asset_b" in row) out.asset_b_label = assetIdLabel(row.asset_b);
  if ("asset_in" in row) out.asset_in_label = assetIdLabel(row.asset_in);
  if ("asset_out" in row) out.asset_out_label = assetIdLabel(row.asset_out);
  if ("pair" in row) out.pair_label = pairLabel(row.pair);
  else if ("asset_a" in row && "asset_b" in row) out.pair_label = `${assetIdLabel(row.asset_a)}/${assetIdLabel(row.asset_b)}`;
  return out;
}

function enrichCntRow(row: unknown): unknown {
  if (!isRow(row)) return row;
  return {
    ...row,
    asset_name_label: assetNameFromHex(row.asset_name),
    label: cntTokenLabel(row),
  };
}

function isRow(row: unknown): row is Row {
  return typeof row === "object" && row !== null && !Array.isArray(row);
}

function nonEmpty(v: unknown): string | undefined {
  const s = String(v ?? "").trim();
  return s.length > 0 ? s : undefined;
}
