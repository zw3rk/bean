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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression (D-IDXRANGE), the <b>non-segregated</b> half: {@code
 * ConwayBlockBody.decodeNonSegregated} read the {@code prototype-2026w35} {@code
 * invalid_transactions} set and then asked only {@code invalid.contains((long) i)} for {@code i} in
 * {@code [0, txCount)}. An index past the last transaction named nothing and was silently dropped,
 * so {@code {7}} on a three-transaction body left <b>all three valid</b> — bean spends the inputs
 * where the network takes collateral, with nothing on the wire to announce the fork.
 *
 * <p>(The segregated Conway segment's half of this finding needs the body count, which exists only
 * at {@code ConwayBlockBody.decode}'s call site, and is therefore D-BVEC's third invariant.)
 *
 * <h2>The range check is upstream's, and the w35 generation has it</h2>
 *
 * The w35 Dijkstra body decoder — cardano-ledger at {@code d97c6dcaf0^}, the generation before
 * {@code is_valid} moved onto each transaction, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:210-227}:
 *
 * <pre>{@code
 * decCBOR = decodeRecordNamed "DijkstraBlockBodyRaw" (const 4) $ do
 *   invalidTxs :: IntSet <- fold <$> decodeNullMaybe decodeInvalidTxs
 *   txs <- decodeSeq (decodeDijkstraTopTx @era False)
 *   ...
 *   let txsLength = Seq.length txs
 *       inRange x = 0 <= x && x < txsLength
 *   forM_ (IntSet.toList invalidTxs) $ \i ->
 *     unless (inRange i) . fail $ "index is out of range: " <> show i
 * }</pre>
 *
 * The check runs <em>after</em> the transactions are decoded, because that is when the count is
 * known — mirrored here. The same rule is the Alonzo segwit decoder's {@code unless (all inRange
 * isValIdxs)} ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:239-244}), so
 * it is not a w35 novelty.
 *
 * <p>Note that upstream reads each index as {@code decCBOR @Word16}, narrower than the {@code uint
 * .size 4} bean accepts. bean stays lenient on the <em>width</em> (that is L-W35's settled verdict)
 * and rejects on the <em>range</em>, which is strictly the weaker of the two refusals and cannot
 * turn away anything upstream admits: no block can hold 65 536 transactions, so every index
 * upstream's {@code Word16} accepts and bean's range check rejects would have failed upstream's
 * {@code inRange} too.
 */
final class Regression_d_idxrange_invalid_transaction_index_range {

  private static final int SET_TAG = 258;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal, decodable Conway transaction body (one input, one output, a fee). */
  private static byte[] txBody(int fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(SET_TAG)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(1)
        .writeUInt(1_000_000)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] witnessSet() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /**
   * A {@code prototype-2026w35} body: {@code [invalid_transactions/nil, [* transaction],
   * leios_certificate/nil, peras_certificate/nil]}.
   */
  private static byte[] w35Body(int txCount, long... indices) {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeTag(SET_TAG);
    w.writeArrayHeader(indices.length);
    for (long index : indices) {
      w.writeUInt(index);
    }
    w.writeArrayHeader(txCount);
    for (int i = 0; i < txCount; i++) {
      w.writeArrayHeader(3)
          .writeEncoded(txBody(170_000 + i))
          .writeEncoded(witnessSet())
          .writeNull();
    }
    return w.writeNull().writeNull().toByteArray();
  }

  /** A {@code prototype-2026w36} body — no {@code invalid_transactions}; validity is per tx. */
  private static byte[] w36Body(boolean... validity) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeArrayHeader(validity.length);
    for (int i = 0; i < validity.length; i++) {
      w.writeArrayHeader(4)
          .writeEncoded(txBody(170_000 + i))
          .writeEncoded(witnessSet())
          .writeNull()
          .writeBool(validity[i]);
    }
    return w.writeNull().writeNull().toByteArray();
  }

  // ─────────────────────────── (−) out of [0, txCount) ───────────────────────────

  /** The finding's own vector: {@code {7}} on a three-transaction body. */
  @Test
  void indexSevenOnAThreeTransactionBodyIsRejected() {
    byte[] body = w35Body(3, 7L);
    RuntimeException rejected =
        assertThrows(RuntimeException.class, () -> ConwayBlockBody.decodeNonSegregated(body));
    assertTrue(
        rejected.getMessage().contains("range"),
        "the refusal must name the range: " + rejected.getMessage());
  }

  /** The first index past the end — {@code inRange x = 0 <= x && x < txsLength} is exclusive. */
  @Test
  void anIndexEqualToTheTransactionCountIsRejected() {
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decodeNonSegregated(w35Body(1, 1L)));
  }

  /** One in-range and one out-of-range index: {@code forM_} fails on the first bad one. */
  @Test
  void aMixOfInRangeAndOutOfRangeIndicesIsRejected() {
    assertThrows(
        RuntimeException.class, () -> ConwayBlockBody.decodeNonSegregated(w35Body(2, 0L, 5L)));
  }

  /** Any index at all when the body carries no transactions. */
  @Test
  void anyIndexOnAnEmptyBodyIsRejected() {
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decodeNonSegregated(w35Body(0, 0L)));
  }

  // ─────────────── (+) the domain that must keep working ───────────────

  /** Index 0 still marks the first transaction phase-2 invalid. */
  @Test
  void indexZeroStillMarksTheFirstTransactionInvalid() {
    ConwayBlockBody body = ConwayBlockBody.decodeNonSegregated(w35Body(2, 0L));
    assertEquals(2, body.transactions().size());
    assertFalse(body.transactions().get(0).valid());
    assertTrue(body.transactions().get(1).valid());
  }

  /** Several in-range indices still select exactly those transactions. */
  @Test
  void severalInRangeIndicesStillSelectExactlyThoseTransactions() {
    ConwayBlockBody body = ConwayBlockBody.decodeNonSegregated(w35Body(4, 1L, 3L));
    assertTrue(body.transactions().get(0).valid());
    assertFalse(body.transactions().get(1).valid());
    assertTrue(body.transactions().get(2).valid());
    assertFalse(body.transactions().get(3).valid());
  }

  /** The last index is in range — {@code x < txsLength}, so {@code txCount - 1} must be accepted. */
  @Test
  void theLastTransactionsIndexIsInRange() {
    ConwayBlockBody body = ConwayBlockBody.decodeNonSegregated(w35Body(3, 2L));
    assertTrue(body.transactions().get(0).valid());
    assertTrue(body.transactions().get(1).valid());
    assertFalse(body.transactions().get(2).valid());
  }

  /** An empty {@code invalid_transactions} set on an empty body — the boundary case. */
  @Test
  void anEmptyBodyWithNoIndicesStillDecodes() {
    ConwayBlockBody body = assertDoesNotThrow(() -> ConwayBlockBody.decodeNonSegregated(w35Body(0)));
    assertEquals(0, body.transactions().size());
  }

  /** A {@code nil} {@code invalid_transactions} — the shape a block with no failures carries. */
  @Test
  void aNilInvalidTransactionsSetStillDecodes() {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull().writeArrayHeader(1);
    w.writeArrayHeader(3).writeEncoded(txBody(170_000)).writeEncoded(witnessSet()).writeNull();
    byte[] body = w.writeNull().writeNull().toByteArray();
    ConwayBlockBody decoded = assertDoesNotThrow(() -> ConwayBlockBody.decodeNonSegregated(body));
    assertTrue(decoded.transactions().get(0).valid());
  }

  /** The w36 generation carries no index set at all and must be untouched by the range rule. */
  @Test
  void theW36GenerationIsUnaffected() {
    ConwayBlockBody body =
        assertDoesNotThrow(() -> ConwayBlockBody.decodeNonSegregated(w36Body(true, false)));
    assertEquals(2, body.transactions().size());
    assertTrue(body.transactions().get(0).valid());
    assertFalse(body.transactions().get(1).valid());
  }
}
