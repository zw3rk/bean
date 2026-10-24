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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.Test;

/**
 * Indefinite-length (chunked) byte and text strings in a transaction part are refused below decoder
 * version 12, as cardano-ledger-binary's {@code decodeBytes} / {@code decodeByteArray} / {@code
 * decodeString} refuse them ({@code Decoding/Decoder.hs:358-363, :1379-1384, :1555-1560} at {@code
 * a8202cd7f3}; the era's decoder version is {@code eraProtVerLow}, 9 for Conway and 12 for
 * Dijkstra). Two positions take the chunked form at every version: Plutus {@code Data} (witness set
 * key 4, a redeemer's data) and metadata. Every input is hand-built from the shape of the rule;
 * each minus case names the dataset sample whose shape it mirrors.
 */
final class TxPartGrammarChunkedStringsTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final int CONWAY = 9;
  private static final int DIJKSTRA = 12;

  /** A string head of {@code major} for {@code len} bytes. */
  private static String head(int major, int len) {
    return len < 24
        ? String.format("%02x", major * 32 + len)
        : String.format("%02x%02x", major * 32 + 24, len);
  }

  /** Bytes {@code hex}, definite or as two chunks {@code 5f <chunk> <chunk> ff}. */
  private static String bs(String hex, boolean chunked) {
    int n = hex.length() / 2;
    if (!chunked) {
      return head(2, n) + hex;
    }
    int h = (n / 2) * 2;
    return "5f"
        + head(2, h / 2)
        + hex.substring(0, h)
        + head(2, n - h / 2)
        + hex.substring(h)
        + "ff";
  }

  /** The ASCII text {@code s}, definite or chunked in two. */
  private static String tx(String s, boolean chunked) {
    String hex = HEX.formatHex(s.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    if (!chunked) {
      return head(3, s.length()) + hex;
    }
    int h = s.length() / 2;
    return "7f"
        + head(3, h)
        + hex.substring(0, 2 * h)
        + head(3, s.length() - h)
        + hex.substring(2 * h)
        + "ff";
  }

  private static String rep(String hex, int n) {
    return hex.repeat(n);
  }

  private static String h28(boolean c) {
    return bs(rep("33", 28), c);
  }

  private static String h32(boolean c) {
    return bs(rep("22", 32), c);
  }

  private static final String ADDR_HEX = "6100" + rep("44", 27);
  private static final String CRED = "8200" + "581c" + rep("33", 28);

  /** One chunked position of a part: the part, and the part with the string spelled either way. */
  private record Pos(String name, Part part, Function<Boolean, String> build) {}

  private static final List<Pos> POSITIONS =
      List.of(
          // conway:transaction_input/invalid-zap-0/00002-521f68ad5c2fac17
          new Pos("input tx id", Part.BODY, c -> "a10081" + "82" + h32(c) + "00"),
          new Pos(
              "output address, map form",
              Part.BODY,
              c -> "a10181a3" + "00" + bs(ADDR_HEX, c) + "0101" + "0200"),
          new Pos(
              "output address, array form", Part.BODY, c -> "a1018182" + bs(ADDR_HEX, c) + "01"),
          // conway:value/invalid-zap-0/00001-56309cd34863dabe
          new Pos(
              "mint policy id", Part.BODY, c -> "a109a1" + bs(rep("55", 28), c) + "a14161" + "01"),
          new Pos(
              "mint asset name",
              Part.BODY,
              c -> "a109a1" + bs(rep("55", 28), false) + "a1" + bs("6161", c) + "01"),
          new Pos(
              "output value policy and asset",
              Part.BODY,
              c ->
                  "a1018182"
                      + bs(ADDR_HEX, false)
                      + "8201a1"
                      + bs(rep("55", 28), c)
                      + "a1"
                      + bs("6161", c)
                      + "01"),
          // conway:datum_option/invalid-zap-0/00006-09161eadc97d039b
          new Pos(
              "legacy datum hash",
              Part.BODY,
              c -> "a1018183" + bs(ADDR_HEX, false) + "01" + h32(c)),
          // conway:datum_option/invalid-zap-0/00003-d75b1d489880da40
          new Pos(
              "inline datum wrapper",
              Part.BODY,
              c ->
                  "a10181a3"
                      + "00"
                      + bs(ADDR_HEX, false)
                      + "0101"
                      + "0282"
                      + "01"
                      + "d818"
                      + bs("01", c)),
          new Pos(
              "reference script wrapper",
              Part.BODY,
              c ->
                  "a10181a3"
                      + "00"
                      + bs(ADDR_HEX, false)
                      + "0101"
                      + "03"
                      + "d818"
                      // content: [0, [0, h28]], a native script (decodeCIC "Script" reads it whole)
                      + bs("8200" + "8200" + h28(false), c)),
          // Shelley-to-Babbage update (body key 6): the genesis key hash is a typed string
          new Pos(
              "update genesis key hash",
              Part.BODY,
              c -> "a106" + "82" + "a1" + h28(c) + "a0" + "00"),
          // conway:credential/invalid-zap-0/00001-4b52ba691fc956ed
          new Pos(
              "certificate credential hash", Part.BODY, c -> "a1048182" + "00" + "8200" + h28(c)),
          new Pos(
              "committee certificate anchor url",
              Part.BODY,
              c -> "a10481" + "83" + "0f" + CRED + "82" + tx("https://a.b", c) + h32(false)),
          new Pos(
              "anchor data hash",
              Part.BODY,
              c -> "a10481" + "83" + "0f" + CRED + "82" + tx("https://a.b", false) + h32(c)),
          // conway:relay/invalid-zap-0/00001-ddabfc3b3c6c6b34
          new Pos(
              "relay DNS name",
              Part.BODY,
              c -> "a1048182" + "03" + "8182" + "02" + tx("relay.example", c)),
          new Pos(
              "withdrawal reward account",
              Part.BODY,
              c -> "a105a1" + bs("e0" + rep("66", 28), c) + "01"),
          new Pos(
              "voter credential hash",
              Part.BODY,
              c -> "a113a182" + "00" + h28(c) + "a182" + h32(false) + "00" + "8201f6"),
          new Pos(
              "empty chunked string", Part.BODY, c -> "a10081" + "82" + (c ? "5fff" : "40") + "00"),
          // conway:transaction_witness_set/invalid-zap-0
          new Pos(
              "vkey witness key",
              Part.WITNESS_SET,
              c -> "a10081" + "82" + bs(rep("77", 32), c) + bs(rep("88", 64), false)),
          new Pos(
              "vkey witness signature",
              Part.WITNESS_SET,
              c -> "a10081" + "82" + bs(rep("77", 32), false) + bs(rep("88", 64), c)),
          // conway:native_script/invalid-zap-0/00001-55373cf1733f04dc
          new Pos("native script key hash", Part.WITNESS_SET, c -> "a1018182" + "00" + h28(c)),
          new Pos("plutus script bytes", Part.WITNESS_SET, c -> "a10381" + bs("4e0100", c)),
          // the block path: auxiliary_data_set element, list form and tag-259 form
          new Pos(
              "aux list form native script",
              Part.AUXILIARY_DATA,
              c -> "82a081" + "82" + "00" + h28(c)),
          new Pos(
              "aux tag 259 native script",
              Part.AUXILIARY_DATA,
              c -> "d90103a10181" + "82" + "00" + h28(c)),
          new Pos(
              "aux tag 259 plutus script",
              Part.AUXILIARY_DATA,
              c -> "d90103a10281" + bs("4e0100", c)));

  private static void check(String hex, Part part, int version) {
    TxPartGrammar.check(HEX.parseHex(hex), part, version);
  }

  /** Minus: the chunked spelling is refused at every decoder version below 12. */
  @Test
  void aChunkedTypedStringIsRefusedBelowDecoderVersion12() {
    for (Pos p : POSITIONS) {
      String hex = p.build().apply(true);
      for (int v : new int[] {2, 7, CONWAY, 11}) {
        assertThrows(CborException.class, () -> check(hex, p.part(), v), p.name() + " @" + v);
      }
    }
  }

  /**
   * Plus: the definite twin of every case, and the chunked form at version 12, are accepted —
   * except the tag-259 PlutusV1 entry at version 2, which the {@code guardPlutus} gate (Alonzo,
   * decoder version 5) refuses in the block walk as in the standalone aux reader (SEC-A-1).
   */
  @Test
  void theDefiniteSpellingIsAcceptedAtEveryVersionAndTheChunkedOneFrom12() {
    for (Pos p : POSITIONS) {
      String definite = p.build().apply(false);
      String chunked = p.build().apply(true);
      for (int v : new int[] {2, 7, CONWAY, DIJKSTRA}) {
        if (v == 2 && p.name().equals("aux tag 259 plutus script")) {
          assertThrows(
              CborException.class,
              () -> check(definite, p.part(), v),
              "definite " + p.name() + " @" + v + " is behind guardPlutus (>= 5)");
          continue;
        }
        assertDoesNotThrow(() -> check(definite, p.part(), v), "definite " + p.name() + " @" + v);
      }
      assertDoesNotThrow(() -> check(chunked, p.part(), DIJKSTRA), "chunked " + p.name() + " @12");
    }
  }

  /** The block path walks the auxiliary-data set with the same gate (the block-path gap). */
  @Test
  void theBlockAuxiliaryDataSetIsGatedToo() {
    byte[] bad = HEX.parseHex("a100" + "82a081" + "82" + "00" + h28(true));
    byte[] good = HEX.parseHex("a100" + "82a081" + "82" + "00" + h28(false));
    assertThrows(CborException.class, () -> TxPartGrammar.auxiliaryDataSet(bad, CONWAY));
    assertDoesNotThrow(() -> TxPartGrammar.auxiliaryDataSet(bad, DIJKSTRA));
    assertDoesNotThrow(() -> TxPartGrammar.auxiliaryDataSet(good, CONWAY));
    // the tag-259 form
    byte[] bad259 = HEX.parseHex("a100" + "d90103a10181" + "82" + "00" + h28(true));
    byte[] good259 = HEX.parseHex("a100" + "d90103a10181" + "82" + "00" + h28(false));
    assertThrows(CborException.class, () -> TxPartGrammar.auxiliaryDataSet(bad259, CONWAY));
    assertDoesNotThrow(() -> TxPartGrammar.auxiliaryDataSet(bad259, DIJKSTRA));
    assertDoesNotThrow(() -> TxPartGrammar.auxiliaryDataSet(good259, CONWAY));
  }

  /** A chunked string inside the payload of a {@code #6.24} wrapper is not walked. */
  @Test
  void theContentOfAnInlineDatumWrapperIsNotWalked() {
    String inner = "5f4101ff"; // chunked bytes, as Plutus Data
    String body =
        "a10181a3"
            + "00"
            + bs(ADDR_HEX, false)
            + "0101"
            + "0282"
            + "01"
            + "d818"
            + bs(inner, false);
    assertDoesNotThrow(() -> check(body, Part.BODY, CONWAY));
  }

  /** Plutus Data takes the chunked form at every version: witness key 4 and a redeemer's data. */
  @Test
  void plutusDataMayBeChunkedAtDecoderVersion9() {
    String data70 =
        "5f5840" + rep("ab", 64) + "46" + rep("cd", 6) + "ff"; // 64 + 6, the Preview shape
    String exUnits = "820000";
    for (String hex :
        List.of(
            "a10481" + data70,
            "a10581" + "84" + "00" + "00" + data70 + exUnits, // list form
            "a105a1" + "8200" + "00" + "82" + data70 + exUnits)) { // map form
      assertDoesNotThrow(() -> check(hex, Part.WITNESS_SET, CONWAY), hex);
    }
  }

  /** The redeemer's tag, index and ex_units are typed: only the data is exempt. */
  @Test
  void aChunkedStringOutsideTheRedeemerDataIsRefused() {
    String data = "40";
    assertThrows(
        CborException.class,
        () ->
            check("a10581" + "84" + "00" + "5f4100ff" + data + "820000", Part.WITNESS_SET, CONWAY));
  }

  /** Metadata takes the chunked form at every version, in all three auxiliary-data shapes. */
  @Test
  void metadataMayBeChunkedAtDecoderVersion9() {
    String text = tx("hello", true);
    String bytes = bs("0102", true);
    for (String hex :
        List.of(
            "a101" + text, // Shelley map form
            "a102" + bytes,
            "82a101" + text + "80", // list form, element 0
            "d90103a100a101" + bytes)) { // tag 259, key 0
      assertDoesNotThrow(() -> check(hex, Part.AUXILIARY_DATA, CONWAY), hex);
    }
  }

  /** Normalization takes every form and never refuses (it reads bytes already accepted). */
  @Test
  void normalizeNeverRefusesAChunkedString() {
    for (Pos p : POSITIONS) {
      byte[] part = HEX.parseHex(p.build().apply(true));
      assertDoesNotThrow(() -> TxPartGrammar.normalize(part, p.part()), p.name());
    }
  }

  /**
   * A part that holds a chunked typed string AND an indefinite record is still rewritten: the
   * "never refuse" guard of the walk must not stop {@code normalize} at the chunked string. The
   * record {@code 9f 01 a0 ff} becomes {@code 98 02 01 a0}; the chunked string is left as it is.
   */
  @Test
  void normalizeRewritesARecordBesideAChunkedString() {
    String address = "5f4e" + rep("44", 14) + "4f" + rep("44", 15) + "ff";
    byte[] body = HEX.parseHex("a10181" + "82" + address + "9f01a0ff");
    byte[] expected = HEX.parseHex("a10181" + "82" + address + "980201a0");
    assertArrayEquals(expected, TxPartGrammar.normalize(body, Part.BODY));
  }

  /** {@link #normalizeRewritesARecordBesideAChunkedString} for one transaction output. */
  @Test
  void normalizeOutputRewritesARecordBesideAChunkedString() {
    String address = "5f4e" + rep("44", 14) + "4f" + rep("44", 15) + "ff";
    byte[] output = HEX.parseHex("82" + address + "9f01a0ff");
    byte[] expected = HEX.parseHex("82" + address + "980201a0");
    assertArrayEquals(expected, TxPartGrammar.normalizeOutput(output));
  }
}
