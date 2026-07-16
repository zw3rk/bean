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

import com.zw3rk.bean.cbor.StrictCborReader;
import java.lang.foreign.MemorySegment;

/**
 * A <b>monitor-mode</b> strict-decode check for the <b>standalone-transaction envelope arity</b>
 * (review workstream B5 / CBOR-05). Like {@link StrictMintQuantityCheck} it is <em>not</em> wired
 * into any live accept/reject path — it runs <em>alongside</em> the lenient {@link
 * ConwayTx#decodeTransaction} in the reject-differential harness so a would-be reject can be
 * measured against settled history <b>before</b> any later phase flips it to enforce. Nothing here
 * changes what bean admits, diffuses or forges today.
 *
 * <h2>The gap this observes</h2>
 *
 * <p>A standalone transaction is submitted over the wire as the <b>mempool-submission envelope</b>
 * cardano-ledger calls {@code toCBORForMempoolSubmission} (Alonzo {@code Tx.hs}): a fixed record
 * {@code [transaction_body, transaction_witness_set, is_valid, auxiliary_data / null]} — <b>exactly
 * four</b> elements in Conway ({@code type Tx (ConwayEra c) = AlonzoTx (ConwayEra c)},
 * conway/…/Tx.hs), three in the {@code is_valid}-less Dijkstra shape. bean's lenient {@link
 * ConwayTx#decodeTransaction} reads the array header but then consumes its elements
 * <b>positionally</b> ({@code readRawItem} per part), using the declared count only to decide
 * whether an {@code is_valid} bool is present ({@code n >= 4}); it never requires {@code n ∈ {3,4}}
 * nor that the elements consumed equal the declared header. So a definite array whose header
 * over-declares its length — {@code 0x85} ("array of 5") carrying only the four real parts — is
 * <b>accepted by bean but rejected by the node</b>: the classic "accept-what-the-network-rejects"
 * divergence. N2C {@code LocalTxSubmission} and the direct mempool path reach {@code
 * decodeTransaction} (N2N {@code TxSubmission2} already tears such a peer down), so bean could
 * admit and re-diffuse a transaction the network drops at deserialization.
 *
 * <h2>Why the node rejects it — the source of the strictness</h2>
 *
 * <p>cardano-ledger decodes the envelope with the {@code Coders} record combinator {@code RecD
 * AlonzoTx <*! From <*! From <*! Ann From <*! D (decodeNullMaybe …)} (Alonzo {@code Tx.hs}, the
 * {@code DecCBOR (Annotator (AlonzoTx era))} instance). Its four applied fields make the record
 * decoder {@code decodeRecordNamed "RecD" (const 4)} (cardano-ledger-binary {@code
 * Decoding/Coders.hs}: {@code decodeCount (RecD cn) n = decodeRecordNamed "RecD" (const n) …}), and
 * {@code decodeRecordNamedT} (cardano-ledger-binary {@code Decoding/Decoder.hs}) reads the list
 * header and, for a <b>definite</b> array, calls {@code matchSize} — which fails with {@code
 * DecoderErrorSizeMismatch} on <b>any</b> count ≠ the declared field count (both over- and
 * under-declared). The whole GenTx is decoded with {@code decodeFullAnnotator}, which additionally
 * fails on any bytes left after the record — so <b>trailing content</b> and a <b>declared-but-
 * incomplete</b> array are both node-rejects too. This check reproduces exactly that: an exact
 * definite arity in the era band, and complete input consumption.
 *
 * <h2>One documented over-strictness (indefinite envelopes)</h2>
 *
 * <p>{@code decodeRecordNamedT} <em>also</em> accepts an <b>indefinite-length</b> array carrying
 * exactly the right term count (it decodes the fields then requires an immediate {@code break},
 * "Excess terms in array" otherwise). {@link StrictCborReader#readDefiniteArrayHeader(long, long)}
 * rejects <em>all</em> indefinite arrays, so on that one shape this check is stricter than the
 * node. It is deliberately harmless: real transactions are always encoded with the <b>definite</b>
 * {@code Rec AlonzoTx} form ({@code encodeListLen 4}), so an indefinite envelope never occurs on
 * real traffic (hence zero divergence over settled history), and bean's own lenient {@code
 * decodeTransaction} <em>already</em> rejects an indefinite envelope (it mishandles the {@code
 * is_valid} slot) — so this check introduces <b>no new divergence</b> versus bean's current
 * behaviour. The exact-definite-arity and complete-consumption rules — which <em>are</em>
 * node-enforced — are the part any future enforce flip would rely on; the indefinite sub-rule must
 * not be flipped on its own without accounting for the node's indefinite tolerance. See {@code
 * lode/handoff/2026-07-15-remediation-implementation-handoff.md} (B5).
 *
 * <h2>Faithful navigation</h2>
 *
 * <p>The check reads the same standalone-tx envelope {@link ConwayTx#decodeTransaction} reads, but
 * with the strict {@link StrictCborReader}: it takes the definite array header in the era band
 * {@code [3,4]}, skips exactly the declared number of top-level elements (so a header that over- or
 * under-declares its content is caught — an over-declared header lands out of band, an
 * under-declared one runs {@code skipValue} into end-of-input), then asserts the whole input was
 * consumed. Every byte inside the four parts is skipped, not domain-checked; the sole points at
 * which this check can throw are the envelope arity and complete consumption — the B5 domain — so
 * its zero-false-reject property can be soaked in isolation, exactly as the template B-check.
 */
public final class StrictTxArityCheck {

  private StrictTxArityCheck() {}

  /** Identifier used by the reject-differential harness when reporting a divergence. */
  public static final String ID = "B5-tx-envelope-arity";

  /**
   * The standalone-transaction envelope arity band. Conway's {@code Tx = AlonzoTx} record is a
   * fixed <b>4</b> elements ({@code [body, wits, is_valid, aux/null]}); the {@code is_valid}-less
   * Dijkstra envelope is <b>3</b> ({@code [body, wits, aux/null]}). The band {@code [3,4]} accepts
   * both eras without a false-reject; each era's node decoder pins the exact single value (Conway
   * 4), so this band is intentionally the looser, era-generic bound — it never rejects a valid
   * Conway or Dijkstra envelope, and still catches every out-of-band header ({@code n ∉ {3,4}}).
   */
  private static final int MIN_ARITY = 3;

  private static final int MAX_ARITY = 4;

  /**
   * Inspect a raw standalone-transaction envelope for the strict arity grammar. Returns normally
   * when the envelope is a definite array of {@code 3..4} elements that consumes its input exactly
   * (the strict grammar accepts). Throws {@link com.zw3rk.bean.cbor.CborException} when the
   * envelope is indefinite, its declared arity is out of the {@code [3,4]} band, the declared array
   * is incomplete, or bytes remain after it — i.e. when the strict grammar would reject an envelope
   * the lenient {@link ConwayTx#decodeTransaction} accepted. In monitor mode the harness catches
   * the throw and records it as a divergence; it is never propagated into a live accept/reject
   * decision.
   *
   * @param txEnvelope the verbatim standalone-transaction CBOR ({@code [body, wits, is_valid,
   *     aux/null]}), as an N2C/mempool caller submits it and as {@link ConwayTx#decodeTransaction}
   *     decodes it
   */
  public static void inspect(byte[] txEnvelope) {
    StrictCborReader s = new StrictCborReader(MemorySegment.ofArray(txEnvelope));
    // Definite array, exact era-band arity — rejects an indefinite envelope and n ∉ {3,4}
    // (mirrors decodeRecordNamedT's matchSize on the definite list header).
    long n = s.readDefiniteArrayHeader(MIN_ARITY, MAX_ARITY);
    // Consume exactly the declared number of top-level elements. A header that over-declares its
    // content (0x85 with four real parts) is already out of band above; a header that
    // under-declares
    // (0x84 with three parts) runs skipValue into end-of-input here — the declared-but-incomplete
    // case the node's field decoders also reject.
    for (long i = 0; i < n; i++) {
      s.skipValue();
    }
    // No bytes may remain past the envelope (mirrors decodeFullAnnotator's total-consumption
    // check).
    s.requireFullyConsumed();
  }
}
