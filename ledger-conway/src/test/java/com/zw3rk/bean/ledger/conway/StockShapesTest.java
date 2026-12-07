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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The stock-encoding rules of {@link StockCbor} and the governance shapes of {@link StockShapes}
 * (WS80), each against the cardano-ledger {@code a8202cd7f3} encoder it mirrors. Real values from
 * stock-written snapshots are fixed points of these shapes ({@code logs/ws80-state-scan.log}).
 */
class StockShapesTest {

  private static final HexFormat HEX = HexFormat.of();

  private static String stock(StockCbor.Shape shape, String held) {
    return HEX.formatHex(StockCbor.reencode(shape, HEX.parseHex(held)));
  }

  /**
   * A record reads definite, indefinite and header-first ({@code 9f ff f1 … fk}, {@code RecD} below
   * decoder version 12) and writes definite ({@code Encoding/Coders.hs:192-200}).
   */
  @Test
  void aRecordIsWrittenDefiniteFromEveryAcceptedForm() {
    String anchor = "8268" + "68747470733a2f2f" + "5820" + "22".repeat(32);
    String fields = anchor.substring(2);
    assertEquals(anchor, stock(StockShapes.ANCHOR, anchor));
    assertEquals(anchor, stock(StockShapes.ANCHOR, "9f" + fields + "ff"));
    assertEquals(anchor, stock(StockShapes.ANCHOR, "9fff" + fields));
    assertEquals(anchor, stock(StockShapes.ANCHOR, "9802" + fields));
    assertThrows(CborException.class, () -> stock(StockShapes.ANCHOR, "83" + fields + "00"));
  }

  /**
   * {@code encodeList}: definite up to 23 elements, indefinite above ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding/Encoder.hs:499-508}).
   */
  @Test
  void aListSwitchesToIndefiniteAbove23() {
    StockCbor.Shape list = StockCbor.list(StockCbor.INT);
    assertEquals("97" + "01".repeat(23), stock(list, "9f" + "01".repeat(23) + "ff"));
    assertEquals("9f" + "01".repeat(24) + "ff", stock(list, "9818" + "01".repeat(24)));
  }

  /**
   * {@code encodeSet}: tag 258 and the list rule ({@code Encoder.hs:479-490}); the elements in
   * {@code Ord} order, a duplicate merged ({@code Data.Set}).
   */
  @Test
  void aSetIsTaggedSortedAndMerged() {
    StockCbor.Shape set = StockCbor.set(StockCbor.BYTES, StockCbor.BYTES_ORDER);
    assertEquals("d90102824101" + "4102", stock(set, "83" + "4102" + "4101" + "4102"));
    StringBuilder many = new StringBuilder();
    for (int i = 24; i >= 1; i--) {
      many.append("41").append(String.format("%02x", i));
    }
    StringBuilder sorted = new StringBuilder();
    for (int i = 1; i <= 24; i++) {
      sorted.append("41").append(String.format("%02x", i));
    }
    assertEquals("d901029f" + sorted + "ff", stock(set, "d901029818" + many));
  }

  /**
   * A {@code Credential}-keyed map follows the derived {@code Ord}: {@code ScriptHashObj} before
   * {@code KeyHashObj} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:98-101}).
   */
  @Test
  void credentialKeysPutScriptsBeforeKeys() {
    StockCbor.Shape votes =
        StockCbor.map(StockShapes.CREDENTIAL, StockCbor.UINT, StockCbor.CREDENTIAL_ORDER);
    String key = "8200581c" + "01".repeat(28);
    String script = "8201581c" + "ff".repeat(28);
    assertEquals(
        "a2" + script + "01" + key + "00", stock(votes, "a2" + key + "00" + script + "01"));
  }

  /**
   * A bounded rational is tag 30 over the reduced fraction ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-178}).
   */
  @Test
  void aRationalIsReduced() {
    assertEquals("d81e820103", stock(StockCbor.RATIONAL, "d81e820206"));
    assertEquals("d81e820001", stock(StockCbor.RATIONAL, "d81e820005"));
  }

  /**
   * A {@code PParamsUpdate} writes its keys in field order and refuses a key no era defines ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:248-259}).
   */
  @Test
  void aParameterUpdateIsWrittenInFieldOrder() {
    assertEquals("a20001181d02", stock(StockShapes.PPARAMS_UPDATE, "a2181d020001"));
    assertThrows(CborException.class, () -> stock(StockShapes.PPARAMS_UPDATE, "a10c00"));
  }

  /**
   * {@code GovAction} refuses an unknown constructor rather than guessing ({@code
   * Procedures.hs:979-997}).
   */
  @Test
  void anUnknownGovActionIsRefused() {
    assertThrows(CborException.class, () -> stock(StockShapes.GOV_ACTION, "8107"));
  }

  /** AD95: a rational with a zero denominator fails like upstream decodeRational; 0/n stays. */
  @Test
  void ad95_aZeroDenominatorRationalIsRefused() {
    org.junit.jupiter.api.Assertions.assertThrows(
        com.zw3rk.bean.cbor.CborException.class, () -> stock(StockCbor.RATIONAL, "d81e820100"));
    org.junit.jupiter.api.Assertions.assertThrows(
        com.zw3rk.bean.cbor.CborException.class, () -> stock(StockCbor.RATIONAL, "d81e820000"));
    assertEquals("d81e820001", stock(StockCbor.RATIONAL, "d81e820001"));
  }
}
