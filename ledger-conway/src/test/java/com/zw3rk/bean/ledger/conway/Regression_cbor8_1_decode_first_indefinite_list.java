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

import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * CBOR8-1: the encoder writes a collection with more than 23 elements as an indefinite-length CBOR
 * array ({@code 0x9f ... 0xff}), but {@code decodeFirst} treated the {@code -1} header as an empty
 * failure list, and every inner collection reader looped zero times over an indefinite header and
 * left the items unconsumed. Both the outer list and the inner collections read either framing.
 *
 * <p>(-) cases fail before the fix (first failure lost, inner items unread) and pass after; (+)
 * cases hold on both.
 */
final class Regression_cbor8_1_decode_first_indefinite_list {

  private static List<ConwayApplyTxErr> feeFailures(int count) {
    List<ConwayApplyTxErr> failures = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      failures.add(new ConwayApplyTxErr.FeeTooSmall(100 + i, 1000 + i));
    }
    return failures;
  }

  /** (+) 1 and 23 failures are definite; 24 is indefinite — the first decodes in every case. */
  @Test
  void conwayFailureCounts() {
    for (int count : new int[] {1, 23, 24}) {
      List<ConwayApplyTxErr> failures = feeFailures(count);
      byte[] encoded = HardForkApplyTxErrCodec.encode(failures);
      assertEquals(
          Optional.of(failures.get(0)),
          HardForkApplyTxErrCodec.decodeFirst(encoded),
          "Conway x" + count);
    }
  }

  /** (+) As above for the Dijkstra envelope. */
  @Test
  void dijkstraFailureCounts() {
    for (int count : new int[] {1, 23, 24}) {
      List<ConwayApplyTxErr> failures = feeFailures(count);
      byte[] encoded = HardForkApplyTxErrCodec.encodeDijkstra(failures);
      assertEquals(
          Optional.of(failures.get(0)),
          HardForkApplyTxErrCodec.decodeFirst(encoded),
          "Dijkstra x" + count);
    }
  }

  /**
   * (-) A hand-built indefinite outer failure list with one Conway failure decodes its first
   * element (before the fix the {@code -1} header read as empty).
   */
  @Test
  void conwayIndefiniteOuterList() {
    ConwayApplyTxErr first = new ConwayApplyTxErr.FeeTooSmall(100, 1000);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1); // [Right a]
    w.writeArrayHeader(2).writeUInt(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX);
    w.beginIndefiniteArray(); // the failure list, indefinite with one element
    w.writeArrayHeader(2).writeUInt(1); // ConwayLedgerPredFailure.ConwayUtxowFailure
    w.writeArrayHeader(2).writeUInt(0); // ConwayUtxowPredFailure.UtxoFailure
    w.writeArrayHeader(3).writeUInt(5).writeUInt(100).writeUInt(1000); // FeeTooSmall
    w.writeBreak();
    assertEquals(Optional.of(first), HardForkApplyTxErrCodec.decodeFirst(w.toByteArray()));
  }

  /** (-) As above for the Dijkstra envelope. */
  @Test
  void dijkstraIndefiniteOuterList() {
    ConwayApplyTxErr first = new ConwayApplyTxErr.FeeTooSmall(100, 1000);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1); // [Right a]
    w.writeArrayHeader(2).writeUInt(HardForkApplyTxErrCodec.DIJKSTRA_ERA_INDEX);
    w.beginIndefiniteArray(); // the failure list, indefinite with one element
    w.writeArrayHeader(2).writeUInt(1); // DijkstraMempoolPredFailure.LedgerFailure
    w.writeArrayHeader(2).writeUInt(1); // DijkstraLedgerPredFailure, UtxoFailure arm
    w.writeArrayHeader(2).writeUInt(0);
    w.writeArrayHeader(2).writeUInt(5); // FeeTooSmallUTxO
    w.writeArrayHeader(2).writeUInt(1000).writeUInt(100); // [suppliedFee, minFee]
    w.writeBreak();
    assertEquals(Optional.of(first), HardForkApplyTxErrCodec.decodeFirst(w.toByteArray()));
  }

  /** (-) A Conway BadInputsUTxO whose 258-set holds an indefinite TxIn list still decodes. */
  @Test
  void conwayIndefiniteInnerTxInList() {
    byte[] txId = filled(32, 0x11);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1);
    w.writeArrayHeader(2).writeUInt(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX);
    w.writeArrayHeader(1); // definite failure list, one failure
    w.writeArrayHeader(2).writeUInt(1);
    w.writeArrayHeader(2).writeUInt(0);
    w.writeArrayHeader(2).writeUInt(1); // BadInputsUTxO
    w.writeTag(258);
    w.beginIndefiniteArray(); // the TxIn list, indefinite with one element
    w.writeArrayHeader(2).writeBytes(txId).writeUInt(7);
    w.writeBreak();
    assertBadInputs(w.toByteArray(), txId);
  }

  /** (-) A Dijkstra BadInputsUTxO whose 258-set holds an indefinite TxIn list still decodes. */
  @Test
  void dijkstraIndefiniteInnerTxInList() {
    byte[] txId = filled(32, 0x11);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1);
    w.writeArrayHeader(2).writeUInt(HardForkApplyTxErrCodec.DIJKSTRA_ERA_INDEX);
    w.writeArrayHeader(1); // definite failure list, one failure
    w.writeArrayHeader(2).writeUInt(1); // DijkstraMempoolPredFailure.LedgerFailure
    w.writeArrayHeader(2).writeUInt(1); // DijkstraLedgerPredFailure, UtxoFailure arm
    w.writeArrayHeader(2).writeUInt(0);
    w.writeArrayHeader(2).writeUInt(1); // BadInputsUTxO
    w.writeTag(258);
    w.beginIndefiniteArray(); // the TxIn list, indefinite with one element
    w.writeArrayHeader(2).writeBytes(txId).writeUInt(7);
    w.writeBreak();
    assertBadInputs(w.toByteArray(), txId);
  }

  /** The decoded failure is the single expected input (compared by value: records hold bytes). */
  private static void assertBadInputs(byte[] envelope, byte[] txId) {
    Optional<ConwayApplyTxErr> decoded = HardForkApplyTxErrCodec.decodeFirst(envelope);
    assertTrue(decoded.isPresent(), "first failure must decode");
    ConwayApplyTxErr.BadInputsUtxo bad =
        assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, decoded.get());
    assertEquals(1, bad.inputs().size());
    assertArrayEquals(txId, bad.inputs().get(0).txId());
    assertEquals(7, bad.inputs().get(0).index());
  }
}
