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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.util.HexFormat;
import java.util.List;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * cardano-ledger #6326 (rc-2026w51, ledger pin {@code 8261c3ff4}): {@code decodeBytes}, {@code
 * decodeByteArray} and {@code decodeString} are definite-only at every decoder version ({@code
 * Decoding/Decoder.hs:358-359, :1383-1384, :1555-1556}). Once {@link
 * TxPartGrammar#useDefiniteStringsAtEveryVersion} is armed (by {@code LeiosPrototype.arm(W51)}), a
 * chunked typed string is refused at decoder version 12 too; Plutus {@code Data} (plutus-core's own
 * decoder, {@code Plutus/Data.hs:102}) and metadata ({@code Metadata.hs:166-185}) stay
 * chunk-tolerant. Unarmed (W42/W49), version 12 is unchanged.
 */
final class TxPartGrammarW51DefiniteStringsTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final int DIJKSTRA = 12;

  @AfterEach
  void disarm() {
    TxPartGrammar.useDefiniteStringsAtEveryVersion(false);
  }

  private static String head(int major, int len) {
    return len < 24
        ? String.format("%02x", major * 32 + len)
        : String.format("%02x%02x", major * 32 + 24, len);
  }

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

  private record Pos(String name, Part part, Function<Boolean, String> build) {}

  /** Typed string positions of a Dijkstra transaction (decoder version 12). */
  private static final List<Pos> TYPED =
      List.of(
          new Pos("input tx id", Part.BODY, c -> "a10081" + "82" + h32(c) + "00"),
          new Pos(
              "output address, map form",
              Part.BODY,
              c -> "a10181a3" + "00" + bs(ADDR_HEX, c) + "0101" + "0200"),
          new Pos(
              "mint policy id", Part.BODY, c -> "a109a1" + bs(rep("55", 28), c) + "a14161" + "01"),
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
              "certificate credential hash", Part.BODY, c -> "a1048182" + "00" + "8200" + h28(c)),
          new Pos(
              "committee certificate anchor url (text)",
              Part.BODY,
              c -> "a10481" + "83" + "0f" + CRED + "82" + tx("https://a.b", c) + h32(false)),
          new Pos(
              "relay DNS name (text)",
              Part.BODY,
              c -> "a1048182" + "03" + "8182" + "02" + tx("relay.example", c)),
          new Pos(
              "withdrawal reward account",
              Part.BODY,
              c -> "a105a1" + bs("e0" + rep("66", 28), c) + "01"),
          new Pos(
              "required top-level guard credential",
              Part.BODY,
              c -> "a11818a1" + "8200" + h28(c) + "f6"),
          new Pos(
              "sub-transaction input tx id",
              Part.BODY,
              c -> "a11781" + "83" + "a10081" + "82" + h32(c) + "00" + "a0" + "f6"),
          new Pos(
              "vkey witness key",
              Part.WITNESS_SET,
              c -> "a10081" + "82" + bs(rep("77", 32), c) + bs(rep("88", 64), false)),
          new Pos("native script key hash", Part.WITNESS_SET, c -> "a1018182" + "00" + h28(c)),
          new Pos("plutus v3 script bytes", Part.WITNESS_SET, c -> "a10781" + bs("4e0100", c)),
          new Pos("plutus v4 script bytes", Part.WITNESS_SET, c -> "a10881" + bs("4e0100", c)),
          new Pos(
              "aux tag 259 native script",
              Part.AUXILIARY_DATA,
              c -> "d90103a10181" + "82" + "00" + h28(c)),
          new Pos(
              "aux tag 259 plutus v4 script",
              Part.AUXILIARY_DATA,
              c -> "d90103a10581" + bs("4e0100", c)));

  private static void check(String hex, Part part) {
    TxPartGrammar.check(HEX.parseHex(hex), part, DIJKSTRA);
  }

  /** (−) Armed: every typed position refuses the chunked spelling at decoder version 12. */
  @Test
  void armedRefusesAChunkedTypedStringAtVersion12() {
    TxPartGrammar.useDefiniteStringsAtEveryVersion(true);
    for (Pos p : TYPED) {
      String chunked = p.build().apply(true);
      assertThrows(CborException.class, () -> check(chunked, p.part()), p.name());
    }
  }

  /** (+) Armed: the definite spelling of every position is still accepted. */
  @Test
  void armedAcceptsTheDefiniteSpelling() {
    TxPartGrammar.useDefiniteStringsAtEveryVersion(true);
    for (Pos p : TYPED) {
      String definite = p.build().apply(false);
      assertDoesNotThrow(() -> check(definite, p.part()), p.name());
    }
  }

  /** (+) Unarmed (W42/W49): version 12 still reads the chunked spelling, exactly as before. */
  @Test
  void unarmedVersion12StillReadsChunkedStrings() {
    for (Pos p : TYPED) {
      String chunked = p.build().apply(true);
      assertDoesNotThrow(() -> check(chunked, p.part()), p.name());
    }
  }

  /** (+) Armed: Plutus Data stays chunk-tolerant — witness key 4, a redeemer, a guard datum. */
  @Test
  void armedPlutusDataMayStillBeChunked() {
    TxPartGrammar.useDefiniteStringsAtEveryVersion(true);
    String data70 = "5f5840" + rep("ab", 64) + "46" + rep("cd", 6) + "ff";
    String exUnits = "820000";
    assertDoesNotThrow(() -> check("a10481" + data70, Part.WITNESS_SET), "witness key 4");
    assertDoesNotThrow(
        () -> check("a105a1" + "8200" + "00" + "82" + data70 + exUnits, Part.WITNESS_SET),
        "redeemer data, map form");
    assertDoesNotThrow(
        () -> check("a11818a1" + "8200" + h28(false) + data70, Part.BODY),
        "required top-level guard datum (Data.hs:102 decodes it)");
    assertDoesNotThrow(
        () ->
            check(
                "a10181a3"
                    + "00"
                    + bs(ADDR_HEX, false)
                    + "0101"
                    + "0282"
                    + "01"
                    + "d818"
                    + bs("5f4101ff", false),
                Part.BODY),
        "inline datum content");
  }

  /** (−) Armed: the redeemer's tag, index and ex_units stay typed. */
  @Test
  void armedRedeemerKeyIsTyped() {
    TxPartGrammar.useDefiniteStringsAtEveryVersion(true);
    assertThrows(
        CborException.class,
        () ->
            check("a105a1" + "82" + "00" + "5f4100ff" + "82" + "40" + "820000", Part.WITNESS_SET));
  }

  /** (+) Armed: metadata takes the chunked form, in all three auxiliary-data shapes. */
  @Test
  void armedMetadataMayStillBeChunked() {
    TxPartGrammar.useDefiniteStringsAtEveryVersion(true);
    String text = tx("hello", true);
    String bytes = bs("0102", true);
    for (String hex :
        List.of("a101" + text, "a102" + bytes, "82a101" + text + "80", "d90103a100a101" + bytes)) {
      assertDoesNotThrow(() -> check(hex, Part.AUXILIARY_DATA), hex);
    }
  }

  /** (−/+) A whole mempool envelope through {@link TxEnvelope#read} at version 12. */
  @Test
  void theEnvelopeReaderAppliesTheRule() {
    byte[] chunked = HEX.parseHex("83" + "a10081" + "82" + h32(true) + "00" + "a0" + "f6");
    byte[] definite = HEX.parseHex("83" + "a10081" + "82" + h32(false) + "00" + "a0" + "f6");
    assertDoesNotThrow(() -> TxEnvelope.read(chunked, TxEnvelope.DIJKSTRA_DECODER_VERSION));
    TxPartGrammar.useDefiniteStringsAtEveryVersion(true);
    assertThrows(
        CborException.class, () -> TxEnvelope.read(chunked, TxEnvelope.DIJKSTRA_DECODER_VERSION));
    assertDoesNotThrow(() -> TxEnvelope.read(definite, TxEnvelope.DIJKSTRA_DECODER_VERSION));
  }

  /** The predicate: below 12 always, from 12 only armed, never in the normalize walk. */
  @Test
  void refusesChunkedStringsTruthTable() {
    assertTrue(TxPartGrammar.refusesChunkedStrings(9));
    assertFalse(TxPartGrammar.refusesChunkedStrings(12));
    assertFalse(TxPartGrammar.refusesChunkedStrings(-1));
    TxPartGrammar.useDefiniteStringsAtEveryVersion(true);
    assertTrue(TxPartGrammar.refusesChunkedStrings(9));
    assertTrue(TxPartGrammar.refusesChunkedStrings(12));
    assertFalse(TxPartGrammar.refusesChunkedStrings(-1));
    // normalize never refuses, armed or not
    for (Pos p : TYPED) {
      byte[] part = HEX.parseHex(p.build().apply(true));
      assertDoesNotThrow(() -> TxPartGrammar.normalize(part, p.part()), p.name());
    }
  }
}
