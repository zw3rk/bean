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

import static com.zw3rk.bean.ledger.conway.IndefHex.h32;
import static com.zw3rk.bean.ledger.conway.IndefHex.hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.foreign.MemorySegment;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B: the redeemer map value {@code [data, ex_units]} is the pair instance, {@code
 * decodeTuple 2}: definite only below decoder version 12, either spelling from 12 ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:289-295} at {@code
 * a8202cd7f3}, {@code :296-302} at {@code d93c6546}). The gate is evaluated by the transaction-part
 * walk at the decoder version of the decode, so every entry point (era-less, Conway, a block body
 * at 9 or 12, a witness-set list, a bare witness set) agrees. Mirrors the shape of the dataset's
 * {@code dijkstra:redeemers} samples (hand-built bytes).
 */
class ConwayRedeemerValueVersionGateTest {

  private static final String ADDR = "581d e0" + "11".repeat(28);
  private static final String INDEF_VALUE_WITNESS = "a1 05 a1 82 00 00 9f 00 82 01 02 ff";
  private static final String DEFINITE_VALUE_WITNESS = "a1 05 a1 82 00 00 82 00 82 01 02";

  private static byte[] tx(String witnessSet) {
    String body = IndefHex.body(0, "81 82 " + h32("ab") + " 00", "81 a2 00 " + ADDR + " 01 01", "");
    return hex("84 ", body, " ", witnessSet, " f5 f6");
  }

  // ---- ConwayTx.decodeTransaction: era-less (read at 12), per-version, Conway ----

  @Test
  void eraLessDecodeTakesTheIndefiniteValueAndTheDefiniteTwin() {
    assertEquals(1, ConwayTx.decodeTransaction(tx(INDEF_VALUE_WITNESS)).witnessSet().redeemers().size());
    assertEquals(
        1, ConwayTx.decodeTransaction(tx(DEFINITE_VALUE_WITNESS)).witnessSet().redeemers().size());
  }

  @Test
  void versionedDecodeTakesItFrom12AndRefusesItBelow() {
    byte[] indef = tx(INDEF_VALUE_WITNESS);
    for (int pm : new int[] {9, 10, 11}) {
      assertThrows(RuntimeException.class, () -> ConwayTx.decodeTransaction(indef, pm), "pm " + pm);
      assertEquals(
          1, ConwayTx.decodeTransaction(tx(DEFINITE_VALUE_WITNESS), pm).witnessSet().redeemers().size());
    }
    assertEquals(1, ConwayTx.decodeTransaction(indef, 12).witnessSet().redeemers().size());
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeConwayTransaction(indef));
  }

  // ---- witness-set lists at the block's decoder version ----

  @Test
  void witnessSetListIsGatedByItsDecoderVersionNotItsProtocolMajor() {
    MemorySegment seg = MemorySegment.ofArray(hex("81 ", INDEF_VALUE_WITNESS));
    assertEquals(1, ConwayTx.decodeWitnessSets(seg, 9, 12).get(0).redeemers().size());
    assertThrows(RuntimeException.class, () -> ConwayTx.decodeWitnessSets(seg, 9, 9));
  }

  // ---- a block body, segregated ----

  private static ConwayBlockBody body(int decoderVersion, String witnessSet) {
    String txBody = IndefHex.body(0, "81 82 " + h32("ab") + " 00", "81 a2 00 " + ADDR + " 01 01", "");
    List<byte[]> segments =
        List.of(hex("81", txBody), hex("81 ", witnessSet), hex("a0"), hex("80"));
    return ConwayBlockBody.decode(segments, false, decoderVersion);
  }

  @Test
  void aBodyAt12DecodesTheIndefiniteValueAndAtNineItIsRefused() {
    ConwayBlockBody.BlockTransaction at12 = body(12, INDEF_VALUE_WITNESS).transactions().get(0);
    assertTrue(at12.decoded());
    assertEquals(1, at12.witnessSet().redeemers().size());
    assertThrows(RuntimeException.class, () -> body(9, INDEF_VALUE_WITNESS));
    assertTrue(body(9, DEFINITE_VALUE_WITNESS).transactions().get(0).decoded());
  }

  // ---- a non-segregated (Dijkstra) block body ----

  private static ConwayBlockBody nonSegregated(int protocolMajor, String witnessSet) {
    String txBody = IndefHex.body(0, "81 82 " + h32("ab") + " 00", "81 a2 00 " + ADDR + " 01 01", "");
    byte[] block = hex("84 f6 81 83 ", txBody, " ", witnessSet, " f6 f6 f6");
    return ConwayBlockBody.decodeNonSegregated(block, protocolMajor);
  }

  @Test
  void aNonSegregatedBodyAt12DecodesTheIndefiniteValueAndItsDefiniteTwin() {
    for (String ws : new String[] {INDEF_VALUE_WITNESS, DEFINITE_VALUE_WITNESS}) {
      ConwayBlockBody.BlockTransaction tx = nonSegregated(12, ws).transactions().get(0);
      assertTrue(tx.decoded(), ws);
      assertEquals(1, tx.witnessSet().redeemers().size());
    }
  }

  // ---- the mempool admission, at the protocol major ----

  @Test
  void theMempoolRefusesTheIndefiniteValueBelow12AndTakesItAt12() {
    byte[] indef = tx(INDEF_VALUE_WITNESS);
    for (int pm : new int[] {9, 10, 11}) {
      assertThrows(RuntimeException.class, () -> Mempool.Tx.decode(indef, pm), "pm " + pm);
      assertTrue(Mempool.Tx.decode(tx(DEFINITE_VALUE_WITNESS), pm).valid(), "definite, pm " + pm);
    }
    assertTrue(Mempool.Tx.decode(indef, 12).valid());
    assertTrue(Mempool.Tx.decode(tx(DEFINITE_VALUE_WITNESS), 12).valid());
  }

  // ---- the typed reader is version-neutral, the walk is the gate ----

  @Test
  void theTypedWitnessSetReaderReadsTheValueAtEveryMajor() {
    byte[] ws = hex(INDEF_VALUE_WITNESS);
    for (int pm : new int[] {9, 11, 12}) {
      assertEquals(1, ConwayTx.decodeWitnessSet(ws, pm).redeemers().size(), "pm " + pm);
    }
    assertEquals(1, ConwayTx.decodeWitnessSet(ws).redeemers().size());
  }
}
