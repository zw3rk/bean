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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS75 — the records upstream's {@code RecD} decoders frame header-first before decoder version 12
 * (cardano-ledger {@code a8202cd7f3} {@code Decoding/Coders.hs:482}; see {@link TxPartGrammar}).
 * For each record a transaction can carry: version 9 accepts {@code 8k …} and {@code 9f ff …} and
 * refuses {@code 9f … ff}; version 12 accepts {@code 8k …} and {@code 9f … ff} and refuses {@code
 * 9f ff …}; a definite header must equal the field count at both; and {@link
 * TxPartGrammar#normalize} turns either indefinite form into {@code 98 0k …}, same length.
 */
final class TxPartGrammarTest {

  private static final HexFormat HEX = HexFormat.of();

  private static String rep(String hex, int n) {
    return hex.repeat(n);
  }

  private static final String ADDR = "4401020304";
  private static final String COIN = "1a000f4240";
  private static final String MA = "a1581c" + rep("00", 28) + "a1416101";
  private static final String INPUTS = "d9010281825820" + rep("11", 32) + "00";
  private static final String FEE = "021a00030d40";
  private static final String URL = "6668747470733a"; // "https:"
  private static final String HASH32 = "5820" + rep("22", 32);
  private static final String CRED = "8200581c" + rep("33", 28);

  private static byte[] cat(String... hex) {
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    for (String h : hex) {
      byte[] b = HEX.parseHex(h);
      o.write(b, 0, b.length);
    }
    return o.toByteArray();
  }

  /** The three framings of a k-field record over {@code fields}, plus the normalized one. */
  private record Forms(String definite, String headerFirst, String ordinary, String normalized) {
    static Forms of(int k, String... fields) {
      String f = String.join("", fields);
      return new Forms(
          String.format("%02x", 0x80 + k) + f,
          "9fff" + f,
          "9f" + f + "ff",
          String.format("98%02x", k) + f);
    }
  }

  private static final Forms VALUE = Forms.of(2, COIN, MA);
  private static final Forms ANCHOR = Forms.of(2, URL, HASH32);
  private static final Forms GAID = Forms.of(2, HASH32, "00");
  private static final Forms EX_UNITS = Forms.of(2, "1903e8", "1a000f4240");
  private static final Forms PRICES = Forms.of(2, "d81e820102", "d81e820103");

  private static String body(String... fields) {
    return String.format("a%x", 3 + fields.length / 2)
        + "00"
        + INPUTS
        + "0181"
        + "82"
        + ADDR
        + COIN
        + FEE
        + String.join("", fields);
  }

  private static String outputBody(String value) {
    return "a3" + "00" + INPUTS + "0181" + "82" + ADDR + value + FEE;
  }

  private static void accepts(String hex, Part part, int version) {
    byte[] bytes = cat(hex);
    assertDoesNotThrow(() -> TxPartGrammar.check(bytes, part, version), hex + " @" + version);
  }

  private static void refuses(String hex, Part part, int version) {
    byte[] bytes = cat(hex);
    assertThrows(
        TxPartGrammar.Refused.class,
        () -> TxPartGrammar.check(bytes, part, version),
        hex + " @" + version);
  }

  /** Version 9 and 12 verdicts for a part built around one record, and its normalization. */
  private static void judges(java.util.function.Function<String, String> partOf, Forms f, Part p) {
    judges(partOf, f, p, true);
  }

  /**
   * As above; {@code at12} false for a record whose field does not exist at version 12 (the Shelley
   * to Babbage {@code update}), judged at version 9 only.
   */
  private static void judges(
      java.util.function.Function<String, String> partOf, Forms f, Part p, boolean at12) {
    accepts(partOf.apply(f.definite()), p, 9);
    accepts(partOf.apply(f.headerFirst()), p, 9);
    refuses(partOf.apply(f.ordinary()), p, 9);
    if (at12) {
      accepts(partOf.apply(f.definite()), p, 12);
      refuses(partOf.apply(f.headerFirst()), p, 12);
      accepts(partOf.apply(f.ordinary()), p, 12);
    }

    byte[] headerFirst = cat(partOf.apply(f.headerFirst()));
    byte[] ordinary = cat(partOf.apply(f.ordinary()));
    byte[] normalized = cat(partOf.apply(f.normalized()));
    assertArrayEquals(normalized, TxPartGrammar.normalize(headerFirst, p), "header-first");
    assertArrayEquals(normalized, TxPartGrammar.normalize(ordinary, p), "ordinary");
    assertEquals(headerFirst.length, normalized.length, "lengths are kept");
    byte[] definite = cat(partOf.apply(f.definite()));
    assertSame(definite, TxPartGrammar.normalize(definite, p), "nothing to rewrite");
  }

  @Test
  void anOutputValueIsARecordInTheArrayForm() {
    judges(TxPartGrammarTest::outputBody, VALUE, Part.BODY);
  }

  @Test
  void anOutputValueIsARecordInTheMapForm() {
    judges(
        v -> "a3" + "00" + INPUTS + "0181" + "a2" + "00" + ADDR + "01" + v + FEE, VALUE, Part.BODY);
  }

  @Test
  void theCollateralReturnValueIsARecord() {
    judges(v -> body("10", "82" + ADDR + v), VALUE, Part.BODY);
  }

  @Test
  void aDrepRegistrationAnchorIsARecord() {
    judges(a -> body("04", "81" + "8410" + CRED + "1a001e8480" + a), ANCHOR, Part.BODY);
    accepts(body("04", "81" + "8410" + CRED + "1a001e8480" + "f6"), Part.BODY, 9);
  }

  @Test
  void aDrepUpdateAndACommitteeResignationAnchorAreRecords() {
    judges(
        a -> body("04", "d9010282" + "8312" + CRED + a + "830f" + CRED + "f6"), ANCHOR, Part.BODY);
    judges(a -> body("04", "81" + "830f" + CRED + a), ANCHOR, Part.BODY);
  }

  @Test
  void aCertificateRecordSumMustMatchItsDeclaredSize() {
    refuses(body("04", "81" + "8510" + CRED + "00" + "f6" + "00"), Part.BODY, 9);
    refuses(body("04", "81" + "8310" + CRED + "00" + "f6"), Part.BODY, 9);
  }

  @Test
  void votingProceduresHoldThreeRecords() {
    String voter = "8204581c" + rep("44", 28);
    judges(g -> body("13", "a1" + voter + "a1" + g + "8201f6"), GAID, Part.BODY);
    judges(a -> body("13", "a1" + voter + "a1" + GAID.definite() + "8200" + a), ANCHOR, Part.BODY);
    judges(
        vp -> body("13", "a1" + voter + "a1" + GAID.definite() + vp),
        Forms.of(2, "01", "f6"),
        Part.BODY);
  }

  @Test
  void aProposalProcedureAndItsGovernanceActionHoldRecords() {
    String account = "581de0" + rep("55", 28);
    java.util.function.Function<String, String> withAction =
        action ->
            body(
                "14",
                "81" + Forms.of(4, "1a000186a0", account, action, ANCHOR.definite()).definite());
    // the proposal procedure itself
    judges(
        pp -> body("14", "81" + pp),
        Forms.of(4, "1a000186a0", account, "8106", ANCHOR.definite()),
        Part.BODY);
    // its anchor
    judges(
        a -> body("14", "81" + Forms.of(4, "1a000186a0", account, "8106", a).definite()),
        ANCHOR,
        Part.BODY);
    // a previous-action id (no confidence)
    judges(g -> withAction.apply("8203" + g), GAID, Part.BODY);
    // a constitution and its anchor
    judges(c -> withAction.apply("8305f6" + c), Forms.of(2, ANCHOR.definite(), "f6"), Part.BODY);
    judges(a -> withAction.apply("8305f6" + Forms.of(2, a, "f6").definite()), ANCHOR, Part.BODY);
    // prices and ex units in a parameter change
    judges(p -> withAction.apply("8400f6" + "a113" + p + "f6"), PRICES, Part.BODY);
    judges(e -> withAction.apply("8400f6" + "a114" + e + "f6"), EX_UNITS, Part.BODY);
    judges(e -> withAction.apply("8400f6" + "a115" + e + "f6"), EX_UNITS, Part.BODY);
  }

  @Test
  void theShelleyToBabbageUpdateAndItsParameterRecordsAreRecords() {
    String genesis = "581c" + rep("66", 28);
    judges(u -> body("06", u), Forms.of(2, "a1" + genesis + "a0", "05"), Part.BODY, false);
    judges(e -> body("06", "82" + "a1" + genesis + "a114" + e + "05"), EX_UNITS, Part.BODY, false);
    judges(p -> body("06", "82" + "a1" + genesis + "a113" + p + "05"), PRICES, Part.BODY, false);
  }

  @Test
  void redeemerExUnitsAreRecordsInBothForms() {
    String data = "d87980";
    judges(e -> "a105" + "81" + "84" + "0000" + data + e, EX_UNITS, Part.WITNESS_SET);
    judges(e -> "a105" + "a1" + "820000" + "82" + data + e, EX_UNITS, Part.WITNESS_SET);
  }

  @Test
  void theListFormOfAuxiliaryDataIsARecord() {
    judges(a -> a, Forms.of(2, "a10102", "80"), Part.AUXILIARY_DATA);
    accepts("a10102", Part.AUXILIARY_DATA, 9);
    accepts("d90103a100a10102", Part.AUXILIARY_DATA, 9);
  }

  @Test
  void aDijkstraSubTransactionIsWalkedFromVersion12() {
    String subBody = "a2" + "00" + INPUTS + "0181" + "82" + ADDR + "%s";
    java.util.function.Function<String, String> withSub =
        v -> body("17", "d9010281" + "83" + String.format(subBody, v) + "a0" + "f6");
    accepts(withSub.apply(VALUE.ordinary()), Part.BODY, 12);
    refuses(withSub.apply(VALUE.headerFirst()), Part.BODY, 12);
    byte[] ordinary = cat(withSub.apply(VALUE.ordinary()));
    assertArrayEquals(
        cat(withSub.apply(VALUE.normalized())), TxPartGrammar.normalize(ordinary, Part.BODY));
  }

  @Test
  void nestedIndefiniteRecordsNormalizeTogether() {
    String account = "581de0" + rep("55", 28);
    Forms pp = Forms.of(4, "1a000186a0", account, "8106", ANCHOR.ordinary());
    byte[] ordinary = cat(body("14", "81" + pp.ordinary()));
    Forms ppNorm = Forms.of(4, "1a000186a0", account, "8106", ANCHOR.normalized());
    assertArrayEquals(
        cat(body("14", "81" + ppNorm.normalized())), TxPartGrammar.normalize(ordinary, Part.BODY));
    Forms ppFirst = Forms.of(4, "1a000186a0", account, "8106", ANCHOR.headerFirst());
    assertArrayEquals(
        cat(body("14", "81" + ppNorm.normalized())),
        TxPartGrammar.normalize(cat(body("14", "81" + ppFirst.headerFirst())), Part.BODY));
  }

  @Test
  void aBlockSegmentSplitsWhereUpstreamSplitsIt() {
    byte[] quirky = cat(outputBody(VALUE.headerFirst()));
    byte[] plain = cat(outputBody(VALUE.definite()));
    byte[] segment = cat("82", HEX.formatHex(quirky), HEX.formatHex(plain));

    List<byte[]> bodies = TxPartGrammar.items(segment, Part.BODY, 9);
    assertEquals(2, bodies.size());
    assertArrayEquals(quirky, bodies.get(0));
    assertArrayEquals(plain, bodies.get(1));

    // The structural split cannot: `9f ff` reads as an empty array, the two fields become an extra
    // map entry, and the body ends before its fee.
    CborReader structural = new CborReader(MemorySegment.ofArray(segment));
    structural.readArrayHeader();
    assertFalse(
        structural.readRawItem().byteSize() == quirky.length,
        "a structural skip ends the quirk body elsewhere");

    assertThrows(TxPartGrammar.Refused.class, () -> TxPartGrammar.items(segment, Part.BODY, 12));
  }

  @Test
  void anAuxiliaryDataSetSplitsWhereUpstreamSplitsIt() {
    String aux = Forms.of(2, "a10102", "80").headerFirst();
    byte[] segment = cat("a2", "00", aux, "01", "a10103");
    Map<Integer, byte[]> set = TxPartGrammar.auxiliaryDataSet(segment, 9);
    assertEquals(2, set.size());
    assertArrayEquals(cat(aux), set.get(0));
    assertArrayEquals(cat("a10103"), set.get(1));
    assertThrows(TxPartGrammar.Refused.class, () -> TxPartGrammar.auxiliaryDataSet(segment, 12));
  }

  @Test
  void normalizeLeavesBytesItCannotFrameAlone() {
    byte[] truncated = cat("a1019f");
    assertSame(truncated, TxPartGrammar.normalize(truncated, Part.BODY));
    byte[] wrongArity = cat(outputBody("83" + COIN + MA + "00"));
    assertSame(wrongArity, TxPartGrammar.normalize(wrongArity, Part.BODY));
  }

  @Test
  void normalizeOutputRewritesTheValueRecord() {
    byte[] out = cat("82", ADDR, VALUE.headerFirst());
    assertArrayEquals(cat("82", ADDR, VALUE.normalized()), TxPartGrammar.normalizeOutput(out));
    byte[] map = cat("a2", "00", ADDR, "01", VALUE.ordinary());
    assertArrayEquals(
        cat("a2", "00", ADDR, "01", VALUE.normalized()), TxPartGrammar.normalizeOutput(map));
  }

  /**
   * T95 (S1-R7-C2) — a {@code 0x9f} byte inside a byte-string payload is data, not an indefinite
   * record header: {@code normalize} walks once, finds nothing to rewrite, and returns the same
   * array on every repeated call (the per-thread memo), while genuine indefinite headers still
   * rewrite to a new array.
   */
  @Test
  void a9fByteInsideAByteStringIsNotRewalked() {
    // A definite body whose input tx hash carries a 0x9f byte: the walk succeeds with no edits.
    String hash9f = "9f" + rep("11", 31);
    byte[] part =
        cat("a3" + "00" + "d9010281825820" + hash9f + "00" + "0181" + "82" + ADDR + COIN + FEE);
    assertSame(part, TxPartGrammar.normalize(part, Part.BODY));
    assertSame(part, TxPartGrammar.normalize(part, Part.BODY));
    assertSame(part, TxPartGrammar.normalize(part, Part.BODY));

    // Genuine indefinite headers still rewrite.
    byte[] ordinary = cat(outputBody(VALUE.ordinary()));
    byte[] rewritten = TxPartGrammar.normalize(ordinary, Part.BODY);
    assertNotSame(ordinary, rewritten);
    assertArrayEquals(cat(outputBody(VALUE.normalized())), rewritten);
  }

  @Test
  void a9fByteInsideAnOutputByteStringIsNotRewalked() {
    // A definite output whose asset policy id carries a 0x9f byte.
    String value9f = "82" + COIN + "a1581c" + "9f" + rep("00", 27) + "a1416101";
    byte[] output = cat("82", ADDR, value9f);
    assertSame(output, TxPartGrammar.normalizeOutput(output));
    assertSame(output, TxPartGrammar.normalizeOutput(output));

    byte[] ordinaryOut = cat("82", ADDR, VALUE.ordinary());
    assertArrayEquals(
        cat("82", ADDR, VALUE.normalized()), TxPartGrammar.normalizeOutput(ordinaryOut));
  }
}
