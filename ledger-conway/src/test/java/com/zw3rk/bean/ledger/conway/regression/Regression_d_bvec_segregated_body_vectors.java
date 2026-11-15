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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (D-BVEC): the segregated Conway block body's three cross-segment invariants did not
 * run by default. {@code ConwayBlockBody.decode} took {@code bodies} and {@code witnessBytes}
 * independently, <b>padded</b> a short witness vector with {@code EMPTY_WITNESS_SET_BYTES} and
 * truncated a long one, and only ever asked {@code auxByIndex.get(i)} / {@code invalid.contains(i)}
 * for {@code i < bodies.size()}. A slot leader could ship 1 body and 3 witness sets — {@code
 * block_body_hash} matches, because he chose the segments — and bean would adopt a block
 * cardano-node fails at deserialization. In the {@code bodies > witnesses} direction the padded
 * transaction reached the fold with an <em>empty</em> witness set.
 *
 * <h2>The three invariants, from the ledger's own decoder</h2>
 *
 * cardano-ledger {@code a8202cd7f3},
 * {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/BlockBody/Internal.hs:220-244} — the {@code
 * DecCBOR (Annotator (AlonzoBlockBody era))} instance Conway reuses:
 *
 * <pre>{@code
 * let bodiesLength = length bodies
 *     inRange x = (0 <= x) && (x <= (bodiesLength - 1))
 *     witsLength = length wits
 * (auxData, auxDataAnn) <- withSlice $ do
 *   auxDataMap <- decCBOR
 *   auxDataSeqDecoder bodiesLength auxDataMap
 * (isValIdxs, isValAnn) <- withSlice decCBOR
 * unless (bodiesLength == witsLength) $ fail "different number of transaction bodies (…)"
 * unless (all inRange isValIdxs) $ fail "Some IsValid index is not in the range: 0 .. …"
 * }</pre>
 *
 * with {@code auxDataSeqDecoder} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:232-238}) failing "Some
 * Auxiliarydata index is not in the range: 0 .. (b-1)". The {@code b == w} guard and the
 * auxiliary-index range are not Alonzo novelties: Shelley's own body decoder ({@code
 * BlockBody/Internal.hs:259-271}) already carries both, so all three bind on every segwit era bean
 * folds, and none is a posture question — no valid block can violate them.
 *
 * <p>The (+) cases below pin the shapes that <em>are</em> legal: the pre-Alonzo three-segment body
 * (no {@code invalid_transactions}), the empty body, and a well-formed body whose raw witness bytes
 * must still come back verbatim.
 */
final class Regression_d_bvec_segregated_body_vectors {

  // ────────────────────────────── (−) b != w ──────────────────────────────

  /** The padding direction: 2 bodies, 1 witness set — tx 1 used to reach the fold unwitnessed. */
  @Test
  void aShortWitnessVectorIsRejectedRatherThanPadded() {
    List<byte[]> segments = List.of(bodies(2), witnesses(1), auxSet(), invalidSet());
    RuntimeException rejected =
        assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments));
    assertFalse(rejected.getMessage() == null, "the refusal must say why");
  }

  /** The truncating direction: 1 body, 3 witness sets — the extra two used to be dropped. */
  @Test
  void aLongWitnessVectorIsRejectedRatherThanTruncated() {
    List<byte[]> segments = List.of(bodies(1), witnesses(3), auxSet(), invalidSet());
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments));
  }

  /** Witness sets with no bodies at all. */
  @Test
  void witnessSetsWithNoBodiesAreRejected() {
    List<byte[]> segments = List.of(bodies(0), witnesses(2), auxSet(), invalidSet());
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments));
  }

  // ─────────────────────── (−) the two index-range invariants ───────────────────────

  /** An {@code auxiliary_data_set} key equal to the body count is out of {@code [0, b)}. */
  @Test
  void anAuxiliaryDataIndexAtTheBodyCountIsRejected() {
    List<byte[]> segments = List.of(bodies(1), witnesses(1), auxSet(1), invalidSet());
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments));
  }

  /** An {@code invalid_transactions} index equal to the body count is out of {@code [0, b)}. */
  @Test
  void anInvalidTransactionIndexAtTheBodyCountIsRejected() {
    List<byte[]> segments = List.of(bodies(1), witnesses(1), auxSet(), invalidSet(1));
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments));
  }

  /** The finding's own vector: index {7} on a 3-transaction body. */
  @Test
  void theIndexSevenOnAThreeTransactionBodyIsRejected() {
    List<byte[]> segments = List.of(bodies(3), witnesses(3), auxSet(), invalidSet(7));
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments));
  }

  // ─────────────────── (+) the shapes real history actually carries ───────────────────

  /** A well-formed body: both vectors agree, every index in range, raw bytes verbatim. */
  @Test
  void aWellFormedBodyStillDecodesByteIdentically() {
    List<byte[]> segments = List.of(bodies(2), witnesses(2), auxSet(0, 1), invalidSet(1));
    ConwayBlockBody decoded = assertDoesNotThrow(() -> ConwayBlockBody.decode(segments));
    assertEquals(2, decoded.transactions().size());
    for (ConwayBlockBody.BlockTransaction tx : decoded.transactions()) {
      assertArrayEquals(validBody(), tx.bodyBytes(), "body bytes verbatim");
      assertArrayEquals(emptyMap(), tx.witnessBytes(), "witness bytes verbatim, never substituted");
      assertArrayEquals(emptyMap(), tx.auxBytes(), "aux bytes verbatim");
    }
    assertEquals(false, decoded.transactions().get(1).valid(), "index 1 is the invalid transaction");
  }

  /** The empty block body — the boundary case the cardinality rule must accept. */
  @Test
  void anEmptyBodyStillDecodes() {
    List<byte[]> segments = List.of(bodies(0), witnesses(0), auxSet(), invalidSet());
    assertEquals(0, ConwayBlockBody.decode(segments).transactions().size());
  }

  /**
   * Shelley, Allegra and Mary have only THREE segments — no {@code invalid_transactions}, because
   * there is no phase 2. The cardinality and auxiliary-index rules still bind there ({@code
   * Shelley/BlockBody/Internal.hs:259-271}), but there is no fourth segment to range-check, so the
   * check must not reach for one.
   */
  @Test
  void aThreeSegmentPreAlonzoBodyStillDecodes() {
    List<byte[]> segments = List.of(bodies(2), witnesses(2), auxSet(0));
    ConwayBlockBody decoded =
        assertDoesNotThrow(() -> ConwayBlockBody.decode(segments, true));
    assertEquals(2, decoded.transactions().size());
    assertEquals(true, decoded.transactions().get(0).valid(), "pre-Alonzo: every tx is valid");
    assertEquals(true, decoded.transactions().get(1).valid());
  }

  /** …and a three-segment body with an out-of-range auxiliary index is still refused. */
  @Test
  void aThreeSegmentBodyWithAnOutOfRangeAuxiliaryIndexIsRejected() {
    List<byte[]> segments = List.of(bodies(1), witnesses(1), auxSet(1));
    assertThrows(RuntimeException.class, () -> ConwayBlockBody.decode(segments, true));
  }

  // ────────────────────────────── fixtures ──────────────────────────────

  /** A minimal real-shape Conway {@code transaction_body} the strict body decoder accepts. */
  private static byte[] validBody() {
    return HexFormat.of()
        .parseHex(
            ("a4"
                    + "00 81 82 5820"
                    + " 0000000000000000000000000000000000000000000000000000000000000000 00"
                    + "01 81 82 581d60" + "00".repeat(28) + " 1a000dbba0"
                    + "02 1a000186a0"
                    + "09 a1 581c 11111111111111111111111111111111111111111111111111111111"
                    + "      a1 4141 1a000f4240")
                .replace(" ", ""));
  }

  private static byte[] emptyMap() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  private static byte[] bodies(int count) {
    CborWriter w = new CborWriter().writeArrayHeader(count);
    for (int i = 0; i < count; i++) {
      w.writeEncoded(validBody());
    }
    return w.toByteArray();
  }

  private static byte[] witnesses(int count) {
    CborWriter w = new CborWriter().writeArrayHeader(count);
    for (int i = 0; i < count; i++) {
      w.writeEncoded(emptyMap());
    }
    return w.toByteArray();
  }

  private static byte[] auxSet(int... indices) {
    CborWriter w = new CborWriter().writeMapHeader(indices.length);
    for (int index : indices) {
      w.writeUInt(index).writeEncoded(emptyMap());
    }
    return w.toByteArray();
  }

  private static byte[] invalidSet(int... indices) {
    CborWriter w = new CborWriter().writeArrayHeader(indices.length);
    for (int index : indices) {
      w.writeUInt(index);
    }
    return w.toByteArray();
  }
}
