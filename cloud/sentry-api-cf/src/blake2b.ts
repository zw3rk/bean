// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Minimal BLAKE2b (RFC 7693), unkeyed, variable digest length — JUST enough to compute Cardano script
// hashes (blake2b-224) in the observatory Worker, which has no native blake2b. 64-bit arithmetic via
// BigInt (masked to 64 bits): correctness over speed — we hash a handful of small scripts per request
// (and the result is edge-cached). Verified against the RFC/known empty-input vectors in the tests.

const MASK = (1n << 64n) - 1n;

const IV = [
  0x6a09e667f3bcc908n, 0xbb67ae8584caa73bn, 0x3c6ef372fe94f82bn, 0xa54ff53a5f1d36f1n,
  0x510e527fade682d1n, 0x9b05688c2b3e6c1fn, 0x1f83d9abfb41bd6bn, 0x5be0cd19137e2179n,
];

// The 12-round message-word permutation.
const SIGMA = [
  [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15],
  [14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3],
  [11, 8, 12, 0, 5, 2, 15, 13, 10, 14, 3, 6, 7, 1, 9, 4],
  [7, 9, 3, 1, 13, 12, 11, 14, 2, 6, 5, 10, 4, 0, 15, 8],
  [9, 0, 5, 7, 2, 4, 10, 15, 14, 1, 11, 12, 6, 8, 3, 13],
  [2, 12, 6, 10, 0, 11, 8, 3, 4, 13, 7, 5, 15, 14, 1, 9],
  [12, 5, 1, 15, 14, 13, 4, 10, 0, 7, 6, 3, 9, 2, 8, 11],
  [13, 11, 7, 14, 12, 1, 3, 9, 5, 0, 15, 4, 8, 6, 2, 10],
  [6, 15, 14, 9, 11, 3, 0, 8, 12, 2, 13, 7, 1, 4, 10, 5],
  [10, 2, 8, 4, 7, 6, 1, 5, 15, 11, 9, 14, 3, 12, 13, 0],
  [0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15],
  [14, 10, 4, 8, 9, 15, 13, 6, 1, 12, 0, 2, 11, 7, 5, 3],
];

const rotr = (x: bigint, n: bigint): bigint => ((x >> n) | (x << (64n - n))) & MASK;

function mix(v: bigint[], a: number, b: number, c: number, d: number, x: bigint, y: bigint): void {
  v[a] = (v[a] + v[b] + x) & MASK;
  v[d] = rotr(v[d] ^ v[a], 32n);
  v[c] = (v[c] + v[d]) & MASK;
  v[b] = rotr(v[b] ^ v[c], 24n);
  v[a] = (v[a] + v[b] + y) & MASK;
  v[d] = rotr(v[d] ^ v[a], 16n);
  v[c] = (v[c] + v[d]) & MASK;
  v[b] = rotr(v[b] ^ v[c], 63n);
}

/** Read 8 bytes little-endian as a 64-bit BigInt. */
function le64(b: Uint8Array, off: number): bigint {
  let r = 0n;
  for (let i = 7; i >= 0; i--) r = (r << 8n) | BigInt(b[off + i] ?? 0);
  return r;
}

/** BLAKE2b compression of one 128-byte block `m` into state `h`; `t` = bytes hashed so far, `last` = final block. */
function compress(h: bigint[], m: Uint8Array, mOff: number, t: bigint, last: boolean): void {
  const v = [...h, ...IV];
  v[12] ^= t & MASK; // low word of the counter (we never exceed 2^64 bytes)
  v[13] ^= 0n; // high word
  if (last) v[14] ^= MASK;
  const w: bigint[] = [];
  for (let i = 0; i < 16; i++) w[i] = le64(m, mOff + i * 8);
  for (let r = 0; r < 12; r++) {
    const s = SIGMA[r];
    mix(v, 0, 4, 8, 12, w[s[0]], w[s[1]]);
    mix(v, 1, 5, 9, 13, w[s[2]], w[s[3]]);
    mix(v, 2, 6, 10, 14, w[s[4]], w[s[5]]);
    mix(v, 3, 7, 11, 15, w[s[6]], w[s[7]]);
    mix(v, 0, 5, 10, 15, w[s[8]], w[s[9]]);
    mix(v, 1, 6, 11, 12, w[s[10]], w[s[11]]);
    mix(v, 2, 7, 8, 13, w[s[12]], w[s[13]]);
    mix(v, 3, 4, 9, 14, w[s[14]], w[s[15]]);
  }
  for (let i = 0; i < 8; i++) h[i] ^= v[i] ^ v[i + 8];
}

/** BLAKE2b (unkeyed) of `input` → `outLen`-byte digest. Cardano script/cred hashes use outLen 28. */
export function blake2b(input: Uint8Array, outLen: number): Uint8Array {
  const h = [...IV];
  h[0] ^= 0x01010000n ^ BigInt(outLen); // parameter block: digest length, no key, fanout/depth = 1
  // Pad to whole 128-byte blocks; the final (possibly short, zero-padded) block is compressed with `last`.
  const blocks = Math.max(1, Math.ceil(input.length / 128));
  const buf = new Uint8Array(blocks * 128);
  buf.set(input);
  let counted = 0;
  for (let i = 0; i < blocks; i++) {
    const isLast = i === blocks - 1;
    counted = isLast ? input.length : counted + 128;
    compress(h, buf, i * 128, BigInt(counted), isLast);
  }
  const out = new Uint8Array(outLen);
  for (let i = 0; i < outLen; i++) out[i] = Number((h[i >> 3] >> BigInt((i & 7) * 8)) & 0xffn);
  return out;
}
