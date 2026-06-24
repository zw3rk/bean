// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Minimal Conway-block CBOR walker — JUST enough to "look inside" a block body fetched from the
// coordinator (GET /v1/bodies/<net>/block/<hash>): the era, the declared block_body_size (→ fullness),
// the tx count, and per-tx input/output/fee. NOT a general CBOR decoder — it reads only the shapes a
// Cardano block actually uses (definite-length arrays/maps, uints, byte/text strings, tags) and SKIPS
// everything it doesn't surface. Stored bodies are `tag24(bstr(block))`, where
//   block = [era, [header, transaction_bodies, transaction_witness_sets, auxiliary_data, invalid_txs]]
//   header = [header_body(10 fields), kes_signature];  header_body[6] = block_body_size
//   tx_body = { 0: inputs (set/array), 1: outputs (array), 2: fee (coin), … }
// Cardano sets are CBOR-tagged 258 (an array wrapped in tag 258) — handled in arrayLen().

/** A bounded, definite-length-only CBOR reader. Throws on indefinite lengths / shapes we don't expect. */
class Reader {
  private readonly view: DataView;
  constructor(
    private readonly b: Uint8Array,
    public p = 0,
  ) {
    this.view = new DataView(b.buffer, b.byteOffset, b.byteLength);
  }

  /** Read one CBOR head → {maj, val}; `val` is the argument (length or value). Rejects indefinite (ai 31). */
  head(): { maj: number; val: number } {
    if (this.p >= this.b.length) throw new Error("cbor: truncated");
    const byte = this.b[this.p++];
    const maj = byte >> 5;
    const ai = byte & 0x1f;
    let val = ai;
    if (ai === 24) val = this.b[this.p++];
    else if (ai === 25) {
      val = this.view.getUint16(this.p);
      this.p += 2;
    } else if (ai === 26) {
      val = this.view.getUint32(this.p);
      this.p += 4;
    } else if (ai === 27) {
      val = Number(this.view.getBigUint64(this.p));
      this.p += 8;
    } else if (ai >= 28) {
      throw new Error(`cbor: unsupported additional-info ${ai}`);
    }
    return { maj, val };
  }

  /** Skip one complete CBOR item, recursing into arrays/maps/tags. */
  skip(): void {
    const { maj, val } = this.head();
    switch (maj) {
      case 0: // uint
      case 1: // nint
      case 7: // simple / float (no payload beyond the head)
        return;
      case 2: // byte string
      case 3: // text string
        this.p += val;
        return;
      case 6: // tag → skip the tagged item
        this.skip();
        return;
      case 4: // array
        for (let i = 0; i < val; i++) this.skip();
        return;
      case 5: // map
        for (let i = 0; i < val; i++) {
          this.skip();
          this.skip();
        }
        return;
      default:
        return;
    }
  }

  /** Read an array length, transparently unwrapping a CBOR set (tag 258, what Cardano uses for sets). */
  arrayLen(): number {
    let h = this.head();
    if (h.maj === 6) h = this.head(); // set: tag 258 wraps the array
    return h.val;
  }
}

/** One transaction's shape — the counts we show without decoding addresses/values. */
export interface TxSummary {
  inputs: number;
  outputs: number;
  fee: number; // lovelace
}

/** The bits of a block body the observatory surfaces. */
export interface BlockContents {
  era: number;
  bodySize: number; // block_body_size declared in the header (bytes) → fullness
  txCount: number;
  txs: TxSummary[];
}

/**
 * Decode a stored block body (`tag24(bstr(block))`) into the parts the observatory shows. Throws on a
 * shape it cannot read (the caller turns that into a graceful "stored but not decodable" response).
 */
export function decodeBlockContents(bytes: Uint8Array): BlockContents {
  const r = new Reader(bytes);

  // Strip tag24(bstr(…)) — the block bytes follow the bstr head in place.
  let h = r.head();
  if (h.maj === 6) h = r.head(); // tag 24 → the bstr head (its bytes ARE the block)

  r.head(); // block = [era, blockdata]
  const era = r.head().val; // era tag (Conway = 7)
  r.head(); // blockdata = [header, tx_bodies, witnesses, aux, invalid]

  // header = [header_body, kes_signature]; header_body[6] = block_body_size.
  r.head(); // header array
  const hbLen = r.head().val; // header_body array length (10 for Conway/Praos)
  for (let i = 0; i < 6; i++) r.skip(); // fields 0..5
  const bodySize = r.head().val; // field 6: block_body_size
  for (let i = 7; i < hbLen; i++) r.skip(); // remaining header_body fields
  r.skip(); // kes_signature

  // transaction_bodies → per-tx in/out/fee.
  const txCount = r.arrayLen();
  const txs: TxSummary[] = [];
  for (let i = 0; i < txCount; i++) {
    const nkeys = r.head().val; // tx_body is a map
    let inputs = 0;
    let outputs = 0;
    let fee = 0;
    for (let k = 0; k < nkeys; k++) {
      const key = r.head().val; // map key (uint)
      if (key === 0) {
        inputs = r.arrayLen();
        for (let x = 0; x < inputs; x++) r.skip();
      } else if (key === 1) {
        outputs = r.arrayLen();
        for (let x = 0; x < outputs; x++) r.skip();
      } else if (key === 2) {
        fee = r.head().val;
      } else {
        r.skip(); // any other field's value
      }
    }
    txs.push({ inputs, outputs, fee });
  }

  return { era, bodySize, txCount, txs };
}
