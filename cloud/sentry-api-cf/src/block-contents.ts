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

import { encodeAddress, assetName, toHex } from "./bech32.ts";
import { blake2b } from "./blake2b.ts";

/** A bounded CBOR reader (definite + indefinite lengths). Throws on truncation / reserved ai 28-30. */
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

  // ── deep-detail readers (the "expand a tx" view, #68) — read VALUES rather than just counting ──────

  /** Read a byte string → its bytes (definite, or chunked-indefinite concatenated). */
  bytes(): Uint8Array {
    let h = this.head();
    if (h.maj === 6) h = this.head(); // unwrap a tag (rare for byte strings here)
    if (h.indef) {
      const chunks: Uint8Array[] = [];
      this.each(h, () => chunks.push(this.bytes()));
      const out = new Uint8Array(chunks.reduce((a, c) => a + c.length, 0));
      let o = 0;
      for (const c of chunks) { out.set(c, o); o += c.length; }
      return out;
    }
    const start = this.p;
    this.p += h.val;
    return this.b.subarray(start, start + h.val);
  }

  /** Inputs → short "txid#index" references (the spent UTxOs' amounts are NOT in the block). */
  readInputRefs(): string[] {
    const refs: string[] = [];
    this.eachCollection(() => {
      this.head(); // input = [tx_id, index] array head
      const txid = toHex(this.bytes());
      const index = this.head().val;
      refs.push((txid.length > 16 ? txid.slice(0, 8) + "…" + txid.slice(-6) : txid) + "#" + index);
    });
    return refs;
  }

  /** One output value → {coin, tokens}: a bare coin (uint), or [coin, multiasset] (the actual tokens). */
  private readValue(): { coin: number; tokens: Token[] } {
    const h = this.head();
    if (h.maj !== 4 && h.maj !== 5) return { coin: h.val, tokens: [] }; // bare coin
    let coin = 0;
    const tokens: Token[] = [];
    let i = 0;
    this.each(h, () => {
      if (i === 0) {
        coin = this.head().val;
      } else {
        const mh = this.head(); // multiasset = { policy => { asset => amount } }
        this.each(mh, () => {
          const policy = toHex(this.bytes()); // policy id (28-byte hash)
          const ih = this.head();
          this.each(ih, () => {
            const name = assetName(this.bytes());
            const amount = this.head().val;
            if (tokens.length < 12) tokens.push({ policy, name, amount }); // cap to bound the response
          });
        });
      }
      i++;
    });
    return { coin, tokens };
  }

  /** One transaction output → {addr (bech32), coin, tokens}. Array-form (legacy) or map-form (Babbage). */
  private readOutput(): { addr: string; coin: number; tokens: Token[] } {
    const h = this.head();
    let addrBytes = new Uint8Array(0);
    let coin = 0;
    let tokens: Token[] = [];
    if (h.maj === 5) {
      this.each(h, () => {
        const k = this.head().val;
        if (k === 0) addrBytes = this.bytes();
        else if (k === 1) ({ coin, tokens } = this.readValue());
        else this.skip();
      });
    } else {
      let i = 0;
      this.each(h, () => {
        if (i === 0) addrBytes = this.bytes();
        else if (i === 1) ({ coin, tokens } = this.readValue());
        else this.skip();
        i++;
      });
    }
    return { addr: encodeAddress(addrBytes), coin, tokens };
  }

  /** Outputs → [{addr, coin, tokens}]. */
  readOutputs(): { addr: string; coin: number; tokens: Token[] }[] {
    const outs: { addr: string; coin: number; tokens: Token[] }[] = [];
    this.eachCollection(() => outs.push(this.readOutput()));
    return outs;
  }

  /** Mint field → minted (+) / burned (−) tokens. Like a value's multiasset, but amounts are SIGNED. */
  readMint(): Token[] {
    const tokens: Token[] = [];
    let h = this.head();
    if (h.maj === 6) h = this.head(); // unwrap a tag, just in case
    this.each(h, () => {
      const policy = toHex(this.bytes());
      const ih = this.head();
      this.each(ih, () => {
        const name = assetName(this.bytes());
        const a = this.head(); // maj 0 → mint (+a.val); maj 1 → burn (CBOR nint = −(a.val+1))
        const amount = a.maj === 1 ? -(a.val + 1) : a.val;
        if (tokens.length < 24) tokens.push({ policy, name, amount });
      });
    });
    return tokens;
  }

  /** Read one plutus_data item, returning its Constr index (the contract "action"/method) or -1 if it
   *  isn't a constructor. Constr i: tag 121+i (0-6), tag 1280+(i-7) (7+), or tag 102 = [i, [fields]]. */
  private constrIndex(): number {
    // PEEK the major type (don't consume) so the non-tag branch can skip() the whole item cleanly.
    if ((this.b[this.p] >> 5) === 6) {
      const tag = this.head().val; // consume the tag head
      if (tag >= 121 && tag <= 127) { this.skip(); return tag - 121; } // Constr 0-6 + its [fields]
      if (tag >= 1280 && tag <= 1400) { this.skip(); return tag - 1280 + 7; } // Constr 7+
      if (tag === 102) { // general form: [index, [fields]]
        this.head(); // the 2-element array head
        const idx = this.head().val;
        this.skip(); // the fields list
        return idx;
      }
      this.skip(); // a non-Constr tag (bignum, etc.) → skip the tagged item
      return -1;
    }
    this.skip(); // a plain datum (int/bytes/list/map) — no constructor
    return -1;
  }

  /** Redeemers → [{purpose, index, action, mem, cpu}]: purpose = spend/mint/cert/… tag, index = which
   *  input/policy it targets, action = the redeemer data's Constr index (the contract method invoked).
   *  Conway map `{ [tag,index] => [data,[mem,cpu]] }` or Babbage array form. */
  readRedeemers(): { purpose: number; index: number; action: number; mem: number; cpu: number }[] {
    const reds: { purpose: number; index: number; action: number; mem: number; cpu: number }[] = [];
    let h = this.head();
    if (h.maj === 6) h = this.head();
    const exUnits = (): { mem: number; cpu: number } => {
      let mem = 0;
      let cpu = 0;
      let ei = 0;
      const eh = this.head();
      this.each(eh, () => {
        if (ei === 0) mem = this.head().val;
        else if (ei === 1) cpu = this.head().val;
        else this.skip();
        ei++;
      });
      return { mem, cpu };
    };
    if (h.maj === 5) {
      this.each(h, () => {
        let purpose = 0;
        let index = 0;
        let ki = 0;
        const kh = this.head(); // key = [tag, index]
        this.each(kh, () => {
          if (ki === 0) purpose = this.head().val;
          else if (ki === 1) index = this.head().val;
          else this.skip();
          ki++;
        });
        let action = -1;
        let mem = 0;
        let cpu = 0;
        let vi = 0;
        const vh = this.head(); // value = [data, ex_units]
        this.each(vh, () => {
          if (vi === 0) action = this.constrIndex();
          else if (vi === 1) ({ mem, cpu } = exUnits());
          else this.skip();
          vi++;
        });
        reds.push({ purpose, index, action, mem, cpu });
      });
    } else {
      this.each(h, () => {
        let purpose = 0;
        let index = 0;
        let action = -1;
        let mem = 0;
        let cpu = 0;
        let ri = 0;
        const rh = this.head(); // [tag, index, data, ex_units]
        this.each(rh, () => {
          if (ri === 0) purpose = this.head().val;
          else if (ri === 1) index = this.head().val;
          else if (ri === 2) action = this.constrIndex();
          else if (ri === 3) ({ mem, cpu } = exUnits());
          else this.skip();
          ri++;
        });
        reds.push({ purpose, index, action, mem, cpu });
      });
    }
    return reds;
  }

  /** Read one CBOR item, returning its raw encoded bytes (to hash a native script in place). */
  rawItem(): Uint8Array {
    const start = this.p;
    this.skip();
    return this.b.subarray(start, this.p);
  }

  /** Witness scripts of one language → [{type, size, hash}]. The hash is the script's on-chain identity:
   *  blake2b-224(language_byte ‖ script). Native (key 1, lang 0x00) hashes its raw CBOR; Plutus v1/v2/v3
   *  (keys 3/6/7, lang 0x01/02/03) hash the byte-string body. */
  readScripts(type: string, langByte: number): { type: string; size: number; hash: string }[] {
    const out: { type: string; size: number; hash: string }[] = [];
    this.eachCollection(() => {
      const body = langByte === 0x00 ? this.rawItem() : this.bytes(); // always consume the script
      if (out.length >= 10) return; // cap the surfaced list (bound the response)
      const tagged = new Uint8Array(body.length + 1);
      tagged[0] = langByte;
      tagged.set(body, 1);
      out.push({ type, size: body.length, hash: toHex(blake2b(tagged, 28)) });
    });
    return out;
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

/** A native-asset entry — policy id (hex), asset name (text if printable else hex), and amount
 *  (signed for mint/burn: + minted, − burned; always positive inside an output). */
export interface Token {
  policy: string;
  name: string;
  amount: number;
}

/** The deep "expand a tx" detail for ONE transaction — decoded on demand (the summary stays small). */
export interface TxDetail {
  index: number;
  ins: string[]; // input references "txid#index" (amounts live in the spent UTxOs, not the block)
  outs: { addr: string; coin: number; tokens: Token[] }[]; // recipient (bech32), lovelace, native tokens
  mint: Token[]; // minted (+) / burned (−) native assets (the tx body's mint field, key 9)
  reds: { purpose: number; index: number; action: number; mem: number; cpu: number }[]; // redeemers: purpose tag (0 spend/1 mint/2 cert/3 reward/4 vote/5 propose), target index, data Constr action, ex-units
  scripts: { type: string; size: number; hash: string }[]; // witness scripts: type (native/plutus_v1/2/3), size, blake2b-224 hash (on-chain id)
}

/**
 * Decode ONE transaction's deep detail (input refs, output addr+value, redeemers) from a stored block
 * body. Re-walks the block, reading tx[txIndex]'s detail and skipping the rest — isolated from
 * decodeBlockContents so a deep-decode edge case can never break the summary. Throws on a shape it
 * cannot read (the caller turns that into a graceful "detail unavailable").
 */
export function decodeTxDetail(bytes: Uint8Array, txIndex: number): TxDetail {
  const r = new Reader(bytes);
  let h = r.head();
  if (h.maj === 6) h = r.head(); // strip tag24(bstr)
  r.head(); // block = [era, blockdata]
  r.head(); // era
  r.head(); // blockdata = [header, tx_bodies, witnesses, aux, invalid]
  r.head(); // header array
  const hbLen = r.head().val;
  for (let i = 0; i < hbLen; i++) r.skip(); // header_body fields
  r.skip(); // kes_signature

  // tx_bodies: read tx[txIndex]'s inputs + outputs, skip the others.
  let ins: string[] = [];
  let outs: TxDetail["outs"] = [];
  let mint: Token[] = [];
  let ti = 0;
  r.eachCollection(() => {
    if (ti === txIndex) {
      r.eachCollection(() => {
        const key = r.head().val;
        if (key === 0) ins = r.readInputRefs();
        else if (key === 1) outs = r.readOutputs();
        else if (key === 9) mint = r.readMint();
        else r.skip();
      });
    } else {
      r.eachCollection(() => { r.head(); r.skip(); }); // skip this tx_body (key + value per pair)
    }
    ti++;
  });

  // transaction_witness_sets: read witness[txIndex]'s redeemers (key 5), skip the rest. Best-effort.
  let reds: TxDetail["reds"] = [];
  const scripts: TxDetail["scripts"] = [];
  try {
    let wi = 0;
    r.eachCollection(() => {
      if (wi === txIndex) {
        r.eachCollection(() => {
          const key = r.head().val;
          if (key === 5) reds = r.readRedeemers();
          else if (key === 1) scripts.push(...r.readScripts("native", 0x00));
          else if (key === 3) scripts.push(...r.readScripts("plutus_v1", 0x01));
          else if (key === 6) scripts.push(...r.readScripts("plutus_v2", 0x02));
          else if (key === 7) scripts.push(...r.readScripts("plutus_v3", 0x03));
          else r.skip();
        });
      } else {
        r.eachCollection(() => { r.head(); r.skip(); });
      }
      wi++;
    });
  } catch {
    /* redeemers/scripts are a best-effort enrichment — the in/out flow stays valid */
  }

  return { index: txIndex, ins, outs, mint, reds, scripts };
}
