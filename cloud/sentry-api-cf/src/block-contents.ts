// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Minimal Conway-block CBOR walker — JUST enough to "look inside" a block body fetched from the
// coordinator (GET /v1/bodies/<net>/block/<hash>): the era, the declared block_body_size (→ fullness),
// the tx count, and per-tx input/output/fee. NOT a general CBOR decoder — it reads only the shapes a
// Cardano block actually uses (definite AND indefinite-length arrays/maps/strings, uints, byte/text
// strings, tags) and SKIPS everything it doesn't surface. Stored bodies are `tag24(bstr(block))`, where
//   block = [era, [header, transaction_bodies, transaction_witness_sets, auxiliary_data, invalid_txs]]
//   header = [header_body(10 fields), kes_signature];  header_body[6] = block_body_size
//   tx_body = { 0: inputs (set/array), 1: outputs (array), 2: fee (coin), … }
//   witness_set = { 1: native_scripts, 3/6/7: plutus v1/v2/v3, 4: datums, 5: redeemers } — counted per tx
// Cardano sets are CBOR-tagged 258 (an array wrapped in tag 258) — handled in arrayLen()/countAndSkip().

/** A bounded, definite-length-only CBOR reader. Throws on indefinite lengths / shapes we don't expect. */
class Reader {
  private readonly view: DataView;
  constructor(
    private readonly b: Uint8Array,
    public p = 0,
  ) {
    this.view = new DataView(b.buffer, b.byteOffset, b.byteLength);
  }

  /** Read one CBOR head → {maj, val, indef}; `val` is the argument (length/value), `indef` flags an
   *  indefinite-length item (ai 31). Rejects only the reserved ai 28-30. */
  head(): { maj: number; val: number; indef: boolean } {
    if (this.p >= this.b.length) throw new Error("cbor: truncated");
    const byte = this.b[this.p++];
    const maj = byte >> 5;
    const ai = byte & 0x1f;
    if (ai === 31) return { maj, val: 0, indef: true }; // indefinite-length (streamed) array/map/string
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
      throw new Error(`cbor: unsupported additional-info ${ai}`); // 28-30 reserved
    }
    return { maj, val, indef: false };
  }

  /** Iterate the body of a just-read array/map head `h`: definite → `h.val` iterations; indefinite →
   *  until the 0xff break (then consume it). Calls `onElem` each iteration (for a map, `onElem` reads a
   *  key→value PAIR). Returns the element count. Cardano nodes stream the parallel tx_bodies /
   *  transaction_witness_sets / auxiliary_data arrays as INDEFINITE-length (CDDL §block), so this is
   *  not exotic — most blocks are definite, but plenty are not (e.g. mainnet block 13,593,799). */
  private each(h: { val: number; indef: boolean }, onElem: () => void): number {
    let n = 0;
    if (h.indef) {
      while (this.p < this.b.length && this.b[this.p] !== 0xff) {
        onElem();
        n++;
      }
      this.p++; // consume the 0xff break
    } else {
      for (let i = 0; i < h.val; i++) {
        onElem();
        n++;
      }
    }
    return n;
  }

  /** Skip one complete CBOR item, recursing into arrays/maps/tags (definite OR indefinite). */
  skip(): void {
    const h = this.head();
    switch (h.maj) {
      case 0: // uint
      case 1: // nint
      case 7: // simple / float (no payload beyond the head)
        return;
      case 2: // byte string
      case 3: // text string (indefinite = chunked: definite chunks until the break)
        if (h.indef) this.each(h, () => this.skip());
        else this.p += h.val;
        return;
      case 6: // tag → skip the tagged item
        this.skip();
        return;
      case 4: // array
        this.each(h, () => this.skip());
        return;
      case 5: // map
        this.each(h, () => {
          this.skip();
          this.skip();
        });
        return;
      default:
        return;
    }
  }

  /**
   * Read a collection head — an array (maj 4), a CBOR set (tag 258 + array), or a map (maj 5) — then
   * iterate its elements (definite OR indefinite), calling `onElem` per element (per key→value PAIR for
   * a map). Returns the element count. The unified primitive for every collection we walk.
   */
  eachCollection(onElem: () => void): number {
    let h = this.head();
    if (h.maj === 6) h = this.head(); // unwrap a set tag (258) → the array head
    return this.each(h, onElem);
  }

  /** Read a collection value and CONSUME it (skipping every element), returning its element count. Maps
   *  (e.g. Conway redeemers `{ [tag,index] => [data, ex_units] }`) count key→value pairs. */
  countAndSkip(): number {
    let h = this.head();
    if (h.maj === 6) h = this.head(); // unwrap a set tag (258)
    if (h.maj === 5) return this.each(h, () => { this.skip(); this.skip(); }); // map: count pairs
    return this.each(h, () => this.skip()); // array / set-array: count items
  }
}

/** One transaction's shape — the counts we show without decoding addresses/values. */
export interface TxSummary {
  inputs: number;
  outputs: number;
  fee: number; // lovelace
  sizeBytes: number; // tx_body bytes + its witness_set bytes (the bulk of the on-wire tx size)
  // Witness-set "peek" — element counts only (we never decode the scripts/data themselves).
  nativeScripts: number; // key 1
  plutusScripts: number; // keys 3/6/7 (Plutus v1/v2/v3) summed
  datums: number; // key 4 (plutus_data)
  redeemers: number; // key 5 (array in Babbage, map in Conway)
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

  // transaction_bodies → per-tx in/out/fee (a definite OR indefinite-length array of tx_body maps).
  const txs: TxSummary[] = [];
  r.eachCollection(() => {
    const start = r.p; // tx_body byte span — added to its witness span below for the per-tx size
    let inputs = 0;
    let outputs = 0;
    let fee = 0;
    r.eachCollection(() => {
      // one tx_body key→value pair (the map itself may be definite or indefinite).
      const key = r.head().val;
      if (key === 0) inputs = r.countAndSkip(); // inputs (set/array)
      else if (key === 1) outputs = r.countAndSkip(); // outputs (array)
      else if (key === 2) fee = r.head().val; // fee (coin)
      else r.skip(); // any other field's value
    });
    txs.push({ inputs, outputs, fee, sizeBytes: r.p - start, nativeScripts: 0, plutusScripts: 0, datums: 0, redeemers: 0 });
  });
  const txCount = txs.length;

  // transaction_witness_sets → per-tx script/datum/redeemer counts (a parallel array, one per tx).
  // Best-effort: an unexpected witness shape must NOT lose the tx_body info already decoded, so wrap it.
  try {
    let wi = 0;
    r.eachCollection(() => {
      const wstart = r.p; // witness_set byte span — added to this tx's size
      let nativeScripts = 0;
      let plutusScripts = 0;
      let datums = 0;
      let redeemers = 0;
      r.eachCollection(() => {
        const key = r.head().val;
        if (key === 1) nativeScripts = r.countAndSkip(); // native_scripts
        else if (key === 3 || key === 6 || key === 7) plutusScripts += r.countAndSkip(); // plutus v1/v2/v3
        else if (key === 4) datums = r.countAndSkip(); // plutus_data (datums)
        else if (key === 5) redeemers = r.countAndSkip(); // redeemers (array in Babbage, map in Conway)
        else r.skip(); // vkeywitness(0), bootstrap(2), …
      });
      if (wi < txs.length) {
        txs[wi].nativeScripts = nativeScripts;
        txs[wi].plutusScripts = plutusScripts;
        txs[wi].datums = datums;
        txs[wi].redeemers = redeemers;
        txs[wi].sizeBytes += r.p - wstart;
      }
      wi++;
    });
  } catch {
    /* leave witness counts at their 0 defaults — the decoded tx in/out/fee stays valid */
  }

  return { era, bodySize, txCount, txs };
}
