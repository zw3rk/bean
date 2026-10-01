/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.TxEnvelope;

/**
 * A strict-decode check for the <b>standalone-transaction envelope arity</b> (review workstream B5
 * / CBOR-05). The reject-differential harness runs it in monitor mode; {@link StrictWireValidation}
 * composes the same check at live admission only behind its explicit default-off owner gate.
 *
 * <h2>The rule</h2>
 *
 * <p>A standalone transaction is submitted over the wire as the <b>mempool-submission envelope</b>
 * cardano-ledger calls {@code toCBORForMempoolSubmission}: {@code [transaction_body,
 * transaction_witness_set, is_valid, auxiliary_data / null]} in Conway, {@code [transaction_body,
 * transaction_witness_set, auxiliary_data / null]} in Dijkstra. The node decodes it with {@code
 * decodeRecordNamed} (cardano-ledger {@code a8202cd7f3}, {@code Alonzo/Tx.hs:537-553}; {@code
 * Dijkstra/Tx.hs:144-161}): the flag is present iff the next token is a bool, the record size is 4
 * with it and 3 without, a <b>definite</b> header must equal it ({@code matchSize}, {@code
 * Decoding/Decoder.hs:655-657}, {@code :1358-1365}), an <b>indefinite</b> one must end on the break
 * ({@code :690-698}), and {@code decodeFullAnnotator} refuses trailing bytes. So a {@code 0x85}
 * header over four real parts, a declared-but-incomplete array and trailing content are all
 * node-rejects.
 *
 * <h2>One grammar (WS71)</h2>
 *
 * <p>This check is {@link TxEnvelope#read}, the one reader {@link ConwayTx#decodeTransaction},
 * {@code DijkstraTx.decodeTransaction}, {@code StandaloneTxEnvelope} and the N2N ingest share. It
 * used to count elements with a strict definite-only reader: it refused every indefinite record
 * (the node accepts one that ends on the break) and accepted {@code [body, wits, null, null]} (the
 * node refuses it: no bool, so the record is 3 against a header of 4). Both differences are gone:
 * the monitor band can no longer disagree with the era decoders it guards, in either direction. Era
 * rules on the flag value ({@code false} in Dijkstra) are the era decoders', not this check's.
 */
public final class StrictTxArityCheck {

  private StrictTxArityCheck() {}

  /** Identifier used by the reject-differential harness when reporting a divergence. */
  public static final String ID = "B5-tx-envelope-arity";

  /**
   * Inspect a raw standalone-transaction envelope for the upstream record grammar. Returns normally
   * when the node's {@code decodeRecordNamed} would accept the envelope. Throws {@link
   * com.zw3rk.bean.cbor.CborException} otherwise: a definite header that is not the record
   * size, an indefinite record that does not end on the break, a bool or break in the auxiliary
   * slot, an incomplete array, or bytes after it. The harness records the throw; the default-off
   * {@link StrictWireValidation} gate may propagate it when explicitly enabled.
   *
   * @param txEnvelope the verbatim standalone-transaction CBOR, as an N2C/mempool caller submits it
   *     and as {@link ConwayTx#decodeTransaction} decodes it
   */
  public static void inspect(byte[] txEnvelope) {
    inspect(txEnvelope, TxEnvelope.DIJKSTRA_DECODER_VERSION);
  }

  /**
   * As {@link #inspect(byte[])}, at an explicit {@code decoderVersion} — for a caller that already
   * knows the transaction's era (WS82), rather than the monitor band's era-neutral default. The
   * 3-vs-4 arity rule itself does not depend on the version; the body/witness-set {@code RecD}
   * record framing (WS75, D-ENV-RECD-QUIRK) and the auxiliary-data grammar (WS73) both do, so a
   * version-9 (Conway) caller must not be checked at version 12 (Dijkstra) — that refuses a valid
   * Conway body framed header-first.
   *
   * @param txEnvelope the verbatim standalone-transaction CBOR
   * @param decoderVersion the era's decoder version ({@link TxEnvelope#CONWAY_DECODER_VERSION} or
   *     {@link TxEnvelope#DIJKSTRA_DECODER_VERSION})
   */
  public static void inspect(byte[] txEnvelope, int decoderVersion) {
    TxEnvelope.read(txEnvelope, decoderVersion);
  }
}
