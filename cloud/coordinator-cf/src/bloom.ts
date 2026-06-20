// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// The "known bodies" Bloom filter — BYTE-IDENTICAL to bean's BloomFilter.java (sentry-event), so a
// sentry built against the JDK type consumes exactly what this Worker serves.
//
// Ids are uniform crypto hashes, so h1/h2 derive straight from the id bytes (no re-hashing) with
// Kirsch–Mitzenmacher double hashing: pos_i = unsigned64(h1 + i*h2) mod m, h1=BE64(id[0..8)),
// h2=BE64(id[8..16)). Wire: "BLM1"(4) ‖ version u8(=1) ‖ k u8 ‖ m u32 (bits, BE) ‖ generation u64 BE
// ‖ ceil(m/8) bytes; bit j at byte j>>3, LSB-first (1<<(j&7)).

const MAGIC = [0x42, 0x4c, 0x4d, 0x31]; // "BLM1"
const VERSION = 1;
const HEADER = 4 + 1 + 1 + 4 + 8;
const U64 = (1n << 64n) - 1n;

function be64(id: Uint8Array, off: number): bigint {
  let v = 0n;
  for (let i = 0; i < 8; i++) {
    const idx = off + i;
    v = (v << 8n) | BigInt(idx < id.length ? id[idx] : 0);
  }
  return v & U64;
}

export class BloomFilter {
  constructor(
    readonly m: number,
    readonly k: number,
    readonly generation: bigint,
    readonly bits: Uint8Array,
  ) {}

  static empty(m: number, k: number, generation: bigint): BloomFilter {
    return new BloomFilter(m, k, generation, new Uint8Array((m + 7) >> 3));
  }

  add(id: Uint8Array): void {
    let combined = be64(id, 0);
    const h2 = be64(id, 8);
    const mBig = BigInt(this.m);
    for (let i = 0; i < this.k; i++) {
      const pos = Number(combined % mBig);
      this.bits[pos >> 3] |= 1 << (pos & 7);
      combined = (combined + h2) & U64;
    }
  }

  mightContain(id: Uint8Array): boolean {
    let combined = be64(id, 0);
    const h2 = be64(id, 8);
    const mBig = BigInt(this.m);
    for (let i = 0; i < this.k; i++) {
      const pos = Number(combined % mBig);
      if ((this.bits[pos >> 3] & (1 << (pos & 7))) === 0) return false;
      combined = (combined + h2) & U64;
    }
    return true;
  }

  toBytes(): Uint8Array {
    const out = new Uint8Array(HEADER + this.bits.length);
    const dv = new DataView(out.buffer);
    out.set(MAGIC, 0);
    out[4] = VERSION;
    out[5] = this.k;
    dv.setUint32(6, this.m, false);
    dv.setBigUint64(10, this.generation, false);
    out.set(this.bits, HEADER);
    return out;
  }

  static fromBytes(wire: Uint8Array): BloomFilter {
    if (wire.length < HEADER) throw new Error("bloom: short header");
    for (let i = 0; i < 4; i++) if (wire[i] !== MAGIC[i]) throw new Error("bloom: bad magic");
    if (wire[4] !== VERSION) throw new Error("bloom: bad version");
    const dv = new DataView(wire.buffer, wire.byteOffset, wire.byteLength);
    const k = wire[5];
    const m = dv.getUint32(6, false);
    const generation = dv.getBigUint64(10, false);
    const wordBytes = (m + 7) >> 3;
    if (wire.length !== HEADER + wordBytes) throw new Error("bloom: bad geometry");
    return new BloomFilter(m, k, generation, wire.slice(HEADER));
  }
}
