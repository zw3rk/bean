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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * A Plutus {@code Data} value the ledger decoder cannot read is refused in a Dijkstra transaction,
 * in the witness set, in an output's inline datum and in a sub-transaction, at decoder version 12.
 * The rule has no version gate (cardano-ledger {@code d93c6546} {@code Plutus/Data.hs:99-103};
 * plutus-core {@code PlutusCore/Data.hs:208-307}); {@code TxWits DijkstraEra = AlonzoTxWits
 * DijkstraEra} ({@code Dijkstra/TxWits.hs:19}).
 *
 * <p>A witness set that holds a guarding redeemer (tag 6) is not typed by bean ({@code
 * DijkstraTx.typeWitnessSet} keeps it untyped); the gate runs in the envelope reader before that,
 * so the Data refusal still applies (mirrors {@code
 * dijkstra:redeemers/invalid-zap-1/00001-86cd55eaedd11084}). Hand-built bytes.
 */
final class DijkstraPlutusDataGateTest {

  private static String hex(String... parts) {
    return String.join("", parts).replace(" ", "");
  }

  private static byte[] bytes(String... parts) {
    return HexFormat.of().parseHex(hex(parts));
  }

  /** {@code {0: [[txid, 0]], 1: [{0: addr, 1: 1}], 2: 1}} with an optional extra output field. */
  private static String body(String outputExtra, int outputFields) {
    return hex(
        "a3 00 81 82 5820" + "33".repeat(32) + " 00",
        " 01 81 a" + (2 + outputFields) + " 00 581d " + "00".repeat(29) + " 01 01 " + outputExtra,
        " 02 01");
  }

  private static String tx(String body, String witnessSet) {
    return hex("83 ", body, " ", witnessSet, " f6");
  }

  private static final String VALID = "5840" + "11".repeat(64);
  private static final String NOT_DATA = "5841" + "11".repeat(65);
  private static final String PLAIN_BODY = body("", 0);

  /** The redeemer map {@code {[tag, 0]: [data, [1, 2]]}} plus optionally a guarding redeemer. */
  private static String redeemers(String data, boolean guarding) {
    return "a1 05 a"
        + (guarding ? "2" : "1")
        + " 82 00 00 82 "
        + data
        + " 82 01 02"
        + (guarding ? " 82 06 00 82 00 82 01 02" : "");
  }

  private static void decode(String txHex) {
    DijkstraTx.decodeTransaction(bytes(txHex), LeiosPrototype.NONE);
  }

  @Test
  void aNotDataWitnessDatumIsRefusedAndItsValidTwinIsNot() {
    assertDoesNotThrow(() -> decode(tx(PLAIN_BODY, "a1 04 81 " + VALID)));
    assertThrows(CborException.class, () -> decode(tx(PLAIN_BODY, "a1 04 81 " + NOT_DATA)));
    assertThrows(CborException.class, () -> decode(tx(PLAIN_BODY, "a1 04 81 6161")));
    assertThrows(CborException.class, () -> decode(tx(PLAIN_BODY, "a1 04 81 d86400")));
  }

  @Test
  void aNotDataRedeemerIsRefusedAndItsValidTwinIsNot() {
    assertDoesNotThrow(() -> decode(tx(PLAIN_BODY, redeemers(VALID, false))));
    assertThrows(CborException.class, () -> decode(tx(PLAIN_BODY, redeemers(NOT_DATA, false))));
  }

  /** The masking form: a guarding redeemer leaves the witness set untyped, not unchecked. */
  @Test
  void aNotDataRedeemerIsRefusedWhenTheWitnessSetAlsoHoldsAGuardingRedeemer() {
    assertDoesNotThrow(() -> decode(tx(PLAIN_BODY, redeemers(VALID, true))));
    assertThrows(CborException.class, () -> decode(tx(PLAIN_BODY, redeemers(NOT_DATA, true))));
  }

  @Test
  void aNotDataInlineDatumIsRefusedAndAnUntaggedOneToo() {
    String inline = "02 82 01 d818 ";
    assertDoesNotThrow(
        () -> decode(tx(body(inline + "5842" + "5840" + "11".repeat(64) + "", 1), "a0")));
    assertThrows(
        CborException.class,
        () -> decode(tx(body(inline + "5843" + "5841" + "11".repeat(65), 1), "a0")));
    assertThrows(CborException.class, () -> decode(tx(body("02 82 01 41 01", 1), "a0")));
  }

  /** A sub-transaction's witness set and outputs are walked at the same version. */
  @Test
  void aSubTransactionWithANotDataDatumIsRefused() {
    String sub = "83 " + PLAIN_BODY + " a1 04 81 ";
    String topBody = hex("a4 00 81 82 5820" + "44".repeat(32) + " 00 01 80 02 01 17 81 ");
    assertDoesNotThrow(() -> decode(hex("83 ", topBody, sub, VALID, " f6 a0 f6")));
    assertThrows(
        CborException.class, () -> decode(hex("83 ", topBody, sub, NOT_DATA, " f6 a0 f6")));
  }
}
