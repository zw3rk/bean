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
 * {@link StockTxOut}: an output encoded as a stock node serves it over N2C (WS80). The serve path
 * itself is pinned by {@code Regression_ws80_n2c_utxo_served_as_a_stock_node_encodes}; these cover
 * the parts of {@code BabbageTxOut}'s encoding that test does not (cardano-ledger {@code
 * a8202cd7f3}, cited per case).
 */
class StockTxOutTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String ADDR = "581d60" + "11".repeat(28);

  private static String stock(String held) {
    return HEX.formatHex(StockTxOut.encode(HEX.parseHex(held)));
  }

  /**
   * A real mainnet snapshot output (epoch 652 {@code tables}, MemPack tag 0) whose pointer is out
   * of the {@code Word32}/{@code Word16} range. The stock node holds and serves these address bytes
   * (the {@code MemPack} value keeps them); only Conway's decoder of a new output would refuse the
   * pointer ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:769-778}).
   */
  @Test
  void anOutOfRangePointerFromASnapshotIsServedAsHeld() {
    String address =
        "5826412813b99a80cfb3f1cf95653b169b17035963544837b7ce33d30710a8e710a09072c78ccf01";
    assertEquals("82" + address + "1a00989680", stock("a200" + address + "011a00989680"));
  }

  /**
   * A reference script is {@code #6.24(bytes)} of {@code EncCBOR AlonzoScript}: the language and,
   * for a timelock, its kept bytes ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:
   * 718-726}; {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Encoding.hs:82-85}). An
   * indefinite {@code [language, script]} comes back definite; the timelock's own bytes stay.
   */
  @Test
  void aReferenceScriptIsServedAsTheNestedAlonzoScript() {
    String timelock = "8200581c" + "44".repeat(28);
    String inner = "9f00" + timelock + "ff";
    String innerStock = "8200" + timelock;
    String held = "a300" + ADDR + "011a000f4240" + "03d818" + bstr(inner);
    assertEquals("a300" + ADDR + "011a000f4240" + "03d818" + bstr(innerStock), stock(held));
  }

  /** A Plutus reference script held as a chunked byte string is served definite. */
  @Test
  void aPlutusReferenceScriptIsServedWithDefiniteBytes() {
    String inner = "8203" + "5f" + "42abcd" + "41ef" + "ff";
    String innerStock = "8203" + "43abcdef";
    String held = "a300" + ADDR + "011a000f4240" + "03d818" + bstr(inner);
    assertEquals("a300" + ADDR + "011a000f4240" + "03d818" + bstr(innerStock), stock(held));
  }

  /**
   * An inline datum keeps its bytes ({@code BinaryData}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:211-218}), even an indefinite list
   * inside it.
   */
  @Test
  void anInlineDatumKeepsItsBytes() {
    String datum = "9f0102ff";
    String held = "a300" + ADDR + "011a000f4240" + "028201d818" + bstr(datum);
    assertEquals(held, stock(held));
  }

  /**
   * An address with trailing bytes (accepted, and dropped, by the pre-Babbage decoder: {@code
   * Address.hs:491-503}) is served without them.
   */
  @Test
  void trailingAddressBytesAreDropped() {
    String held = "82" + "581f60" + "11".repeat(28) + "abcd" + "1a000f4240";
    assertEquals("82" + ADDR + "1a000f4240", stock(held));
  }

  /**
   * A zero quantity (pruned by the pre-Conway decoder, {@code
   * eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:327-348}) leaves a value without assets, which
   * is served as the bare coin ({@code :350-353}).
   */
  @Test
  void aValueWhoseAssetsArePrunedIsServedAsTheBareCoin() {
    String held = "82" + ADDR + "82" + "1a000f4240" + "a1581c" + "22".repeat(28) + "a1416100";
    assertEquals("82" + ADDR + "1a000f4240", stock(held));
  }

  /** A bootstrap (Byron) address is kept whole: its decoder consumes all of it. */
  @Test
  void aBootstrapAddressIsKept() {
    // [#6.24(bytes [root, attributes, type]), crc]: the header byte 0x82 is address type 8
    String byron = "82d8185821" + "83581c" + "55".repeat(28) + "a000" + "1a12345678";
    String held = "82" + bstr(byron) + "1a000f4240";
    assertEquals(held, stock(held));
  }

  /** Bytes that are not one transaction output are refused, never served half-decoded. */
  @Test
  void aMalformedOutputIsRefused() {
    assertThrows(CborException.class, () -> StockTxOut.encode(HEX.parseHex("84" + ADDR + "01")));
    assertThrows(CborException.class, () -> StockTxOut.encode(HEX.parseHex("a1" + "05" + "00")));
    assertThrows(
        CborException.class,
        () -> StockTxOut.encode(HEX.parseHex("82" + ADDR + "1a000f4240" + "00")));
  }

  private static String bstr(String hex) {
    int n = hex.length() / 2;
    if (n < 24) {
      return String.format("%02x", 0x40 | n) + hex;
    }
    if (n < 256) {
      return "58" + String.format("%02x", n) + hex;
    }
    return "59" + String.format("%04x", n) + hex;
  }
}
