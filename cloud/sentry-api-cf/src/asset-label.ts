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
  const displayBytes = trimDisplayEdges(nameWithoutCip67Label(bytes));
  if (displayBytes.length === 0) return "";
  for (const b of displayBytes) if (b < 0x20 || b > 0x7e) return rawAssetNameFallback(h);
  return displayBytes.map((b) => String.fromCharCode(b)).join("");
}

function nameWithoutCip67Label(bytes: number[]): number[] {
  const label = cip67LabelOf(bytes);
  return label === undefined ? bytes : bytes.slice(4);
}

function trimDisplayEdges(bytes: number[]): number[] {
  let start = 0;
  let end = bytes.length;
  while (start < end && isEdgeTrimByte(bytes[start])) start++;
  while (end > start && isEdgeTrimByte(bytes[end - 1])) end--;
  return start === 0 && end === bytes.length ? bytes : bytes.slice(start, end);
}

function isEdgeTrimByte(byte: number): boolean {
  return byte <= 0x20 || byte === 0x7f;
}

function rawAssetNameFallback(hex: string): string {
  const fallback = shortHash(hex, 7, 9);
  return fallback === hex && /^[0-9a-f]{6,16}$/.test(hex) ? "" : fallback;
}

function cip67LabelOf(bytes: number[]): number | undefined {
  if (bytes.length < 4) return undefined;
  const packed = (((bytes[0] << 24) | (bytes[1] << 16) | (bytes[2] << 8) | bytes[3]) >>> 0);
  if ((packed >>> 28) !== 0 || (packed & 0x0f) !== 0) return undefined;
  const label = (packed >>> 12) & 0xffff;
  const checksum = (packed >>> 4) & 0xff;
  return checksum === cip67Crc8([label >>> 8, label & 0xff]) ? label : undefined;
}

function cip67Crc8(bytes: number[]): number {
  let crc = 0;
  for (const b of bytes) {
    crc ^= b & 0xff;
    for (let i = 0; i < 8; i++) {
      crc = (crc & 0x80) !== 0 ? ((crc << 1) ^ 0x07) & 0xff : (crc << 1) & 0xff;
    }
  }
  return crc & 0xff;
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
  if (fingerprint) return shortHash(fingerprint);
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
