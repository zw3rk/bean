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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, Dijkstra witness sets: the sub-transaction witness set is typed at the Dijkstra
 * decoder version (12), where the redeemer map value {@code [data, ex_units]} may be spelled as an
 * indefinite-length array ({@code decodeTuple} is {@code decodeRecordNamed} from version 12, {@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:296-302} at {@code
 * d93c6546}); and the novelty scan reads the list-form redeemer, a record of four ({@code
 * decodeRecordNamed "Redeemer" (const 4)}, {@code Alonzo/TxWits.hs:591-599}), in either spelling so
 * that it stays aligned. Hand-built bytes.
 */
final class DijkstraWitnessRecordsTest {

  private static byte[] hex(String... parts) {
    return HexFormat.of().parseHex(String.join("", parts).replace(" ", ""));
  }

  private static final String SUB_BODY =
      "a2 00 81 82 5820" + "33".repeat(32) + " 00 01 81 a2 00 581d 60" + "00".repeat(28) + " 01 01";

  private static int redeemersOfSubTransaction(String witnessSet) {
    var subs =
        SubTransaction.decodeOrderedSet(
            hex("81 83 ", SUB_BODY, " ", witnessSet, " f6"), LeiosPrototype.NONE);
    return subs.get(0).witnessSet().orElseThrow().redeemers().size();
  }

  // ---- SubTransaction.typeWitnessSet at decoder version 12 ----

  @Test
  void aSubTransactionWitnessSetTakesTheIndefiniteRedeemerValueAndItsDefiniteTwin() {
    assertEquals(1, redeemersOfSubTransaction("a1 05 a1 82 00 00 9f 00 82 01 02 ff"));
    assertEquals(1, redeemersOfSubTransaction("a1 05 a1 82 00 00 82 00 82 01 02"));
  }

  @Test
  void aSubTransactionWitnessSetRefusesTheListFormRedeemers() {
    assertThrows(
        RuntimeException.class, () -> redeemersOfSubTransaction("a1 05 81 84 00 00 00 82 01 02"));
  }

  // ---- DijkstraWitnessSet.scanRedeemers, the list form ----

  @Test
  void theListFormScanFindsAGuardingRedeemerAfterAnIndefiniteOne() {
    // [_ 0 0 0 [1,2] ] then [6 0 0 [1,2]]: the scan must end the first record at its break.
    assertEquals(
        DijkstraWitnessSet.Novelty.GUARDING_REDEEMER,
        DijkstraWitnessSet.recognise(
            hex("a1 05 82 9f 00 00 00 82 01 02 ff 84 06 00 00 82 01 02")));
    assertEquals(
        DijkstraWitnessSet.Novelty.GUARDING_REDEEMER,
        DijkstraWitnessSet.recognise(hex("a1 05 81 9f 06 00 00 82 01 02 ff")));
    // the definite twins
    assertEquals(
        DijkstraWitnessSet.Novelty.GUARDING_REDEEMER,
        DijkstraWitnessSet.recognise(hex("a1 05 82 84 00 00 00 82 01 02 84 06 00 00 82 01 02")));
    assertEquals(
        DijkstraWitnessSet.Novelty.NONE,
        DijkstraWitnessSet.recognise(hex("a1 05 81 9f 00 00 00 82 01 02 ff")));
  }

  @Test
  void theListFormScanReportsNoNoveltyForARedeemerOfTheWrongArity() {
    // a definite record of three: matchSize refuses it, so the scan does not claim a novelty
    assertEquals(
        DijkstraWitnessSet.Novelty.NONE,
        DijkstraWitnessSet.recognise(hex("a1 05 81 83 06 00 00")));
  }
}
