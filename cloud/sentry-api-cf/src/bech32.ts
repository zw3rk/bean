// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Minimal bech32 encoder (BIP-173) — JUST enough to render Cardano output addresses human-readably
// (addr1…/addr_test1…) in the observatory's "look inside a tx" view. Cardano uses bech32 WITHOUT the
// 90-char length cap (addresses are ~58 bytes → ~103 chars), so we don't enforce it. Encode-only; we
// never decode. Pure + dependency-free → unit-testable.

const CHARSET = "qpzry9x8gf2tvdw0s3jn54khce6mua7l";
const GEN = [0x3b6a57b2, 0x26508e6d, 0x1ea119fa, 0x3d4233dd, 0x2a1462b3];

function polymod(values: number[]): number {
  let chk = 1;
  for (const v of values) {
    const top = chk >> 25;
    chk = ((chk & 0x1ffffff) << 5) ^ v;
    for (let i = 0; i < 5; i++) if ((top >> i) & 1) chk ^= GEN[i];
  }
  return chk;
}

function hrpExpand(hrp: string): number[] {
  const out: number[] = [];
  for (let i = 0; i < hrp.length; i++) out.push(hrp.charCodeAt(i) >> 5);
  out.push(0);
  for (let i = 0; i < hrp.length; i++) out.push(hrp.charCodeAt(i) & 31);
  return out;
}

function checksum(hrp: string, data: number[]): number[] {
  const values = [...hrpExpand(hrp), ...data, 0, 0, 0, 0, 0, 0];
  const mod = polymod(values) ^ 1;
  const out: number[] = [];
  for (let i = 0; i < 6; i++) out.push((mod >> (5 * (5 - i))) & 31);
  return out;
}

/** Regroup 8-bit bytes into 5-bit groups (pad the last group with zero bits). */
function convertBits(bytes: Uint8Array): number[] {
  let acc = 0;
  let bits = 0;
  const out: number[] = [];
  for (const b of bytes) {
    acc = (acc << 8) | b;
    bits += 8;
    while (bits >= 5) {
      bits -= 5;
      out.push((acc >> bits) & 31);
    }
  }
  if (bits > 0) out.push((acc << (5 - bits)) & 31);
  return out;
}

/** Encode `bytes` under human-readable prefix `hrp` as a bech32 string (`<hrp>1<data><checksum>`). */
export function bech32Encode(hrp: string, bytes: Uint8Array): string {
  const data = convertBits(bytes);
  const combined = [...data, ...checksum(hrp, data)];
  let s = hrp + "1";
  for (const d of combined) s += CHARSET[d];
  return s;
}

/**
 * Render a Cardano transaction-output address. Shelley addresses (the address-type nibble 0-7, the only
 * kind that appears in outputs) bech32-encode under `addr` (mainnet, network-id nibble 1) or `addr_test`
 * (every testnet, network-id 0). Byron addresses (type 8) are base58, not bech32 — we show a short hex
 * marker for those. An empty/odd address falls back to hex. Never throws (best-effort display).
 */
export function encodeAddress(addr: Uint8Array): string {
  if (!addr || addr.length === 0) return "";
  try {
    const type = (addr[0] >> 4) & 0x0f;
    const networkId = addr[0] & 0x0f;
    if (type === 8) return "byron:" + toHex(addr.subarray(0, 8)) + "…"; // legacy base58 — not bech32
    return bech32Encode(networkId === 1 ? "addr" : "addr_test", addr);
  } catch {
    return toHex(addr.subarray(0, 16)) + "…";
  }
}

/** Lowercase hex of a byte slice. */
export function toHex(b: Uint8Array): string {
  let s = "";
  for (const x of b) s += x.toString(16).padStart(2, "0");
  return s;
}

function cip67LabelOf(bytes: Uint8Array): number | undefined {
  if (bytes.length < 4) return undefined;
  const packed = ((bytes[0] << 24) | (bytes[1] << 16) | (bytes[2] << 8) | bytes[3]) >>> 0;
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

/**
 * Render a Cardano native-asset name. The on-chain name is arbitrary bytes (0-32), but most are short
 * printable ASCII (a ticker like "SUNDAE"); show those as text, otherwise hex. Empty name → "" (the
 * policy's nameless/default asset).
 */
export function assetName(bytes: Uint8Array): string {
  if (!bytes || bytes.length === 0) return "";
  const displayBytes = cip67LabelOf(bytes) === undefined ? bytes : bytes.subarray(4);
  if (displayBytes.length === 0) return "";
  for (const b of displayBytes) if (b < 0x20 || b > 0x7e) return toHex(bytes); // non-printable → hex
  return new TextDecoder().decode(displayBytes);
}
