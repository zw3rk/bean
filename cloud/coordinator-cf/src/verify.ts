// Copyright 2026 zw3rk pte. ltd.
// Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
// SPDX-License-Identifier: Apache-2.0
//
// Verify-and-FLAG at ingest: recompute a captured body's Cardano identity from its bytes and compare
// it to the id its R2 key claims. This is what lets the coordinator route a verified body to the
// canonical `raw/` key (served + bloomed) and a mismatching/undecodable one to a `quarantine/`
// namespace (captured for forensics, never canonical, never bloomed) — so a poisoned body can never
// shadow the honest one nor be served as truth. See lode/runbooks/sentry-mempool-feed.md.

import { CborReader } from "./cbor.ts";
import { blake2b } from "./blake2b.ts";

/**
 * The Cardano transaction id of a captured standalone tx: {@code Blake2b-256} of the
 * {@code transaction_body} — element 0 of the {@code [body, witness_set, is_valid, auxiliary_data]}
 * array, matching bean's {@code ConwayTx.txId} / {@code TxId.cardanoTxId}. The body's <em>verbatim</em>
 * bytes are sliced (never re-encoded), so the id is byte-exact with the ledger. Throws on undecodable
 * input — the caller treats that as unverifiable and quarantines it.
 */
export function txIdOf(txBytes: Uint8Array): Uint8Array {
  const r = new CborReader(txBytes);
  if (r.readArrayHeader() < 1) throw new Error("tx: empty array");
  const body = r.readRawItem(); // element 0 = transaction_body, verbatim
  return blake2b(body, 32);
}

/**
 * The Cardano block id of a captured block: {@code Blake2b-256} of the block <em>header</em>'s
 * verbatim CBOR — matching bean's {@code BlockView.headerHash()}. The header is element 0 of the
 * era block array, after stripping the optional BlockFetch/Serialised {@code #6.24(…)} wrapper and
 * the {@code [eraIdx, eraBlock]} era arm:
 * {@code (#6.24)? → [eraIdx, [header, …segments]] → Blake2b-256(header)}. Byte-exact with the ledger
 * (the header bytes are sliced, never re-encoded). Throws on undecodable / non-parsed-era input —
 * the caller quarantines it.
 */
export function blockIdOf(blockBytes: Uint8Array): Uint8Array {
  let r = new CborReader(blockBytes);
  if (r.peekMajor() === 6) {
    r = new CborReader(r.readCborInCbor()); // strip the optional tag-24 (Serialised) wrapper
  }
  if (r.readArrayHeader() !== 2) throw new Error("block: expected [eraIdx, eraBlock]");
  r.readUInt(); // era index (the header position is the same across parsed eras)
  if (r.readArrayHeader() < 1) throw new Error("block: empty era block");
  const headerCbor = r.readRawItem(); // element 0 = header, verbatim
  return blake2b(headerCbor, 32);
}
