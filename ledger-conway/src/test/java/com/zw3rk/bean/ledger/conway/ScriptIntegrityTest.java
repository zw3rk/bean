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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Byte-exact spec conformance for {@link ScriptIntegrity}'s {@code language views} + {@code
 * script_data_hash} (HE-C3). Each expected vector is computed <b>by hand</b> from the
 * cardano-ledger {@code getLanguageView}/{@code encodeLangViews} algorithm — independent of the
 * implementation — so these are a true oracle for the tricky parts (PlutusV1 double-bagging, the
 * shortLex key order, the indefinite-vs-definite cost-model array, signed-int encoding).
 * Blake2b-256 itself is the vetted library; we verify the preimage assembly + that the hash is
 * exactly {@code Blake2b256(preimage)}.
 */
final class ScriptIntegrityTest {

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  // ---- language views: per-language encoding -------------------------------------------------

  @Test
  void v2DirectDefiniteArray() {
    // V2: key = bare tag 0x01; value = definite array [1,2] = 0x82 0x01 0x02. Map of 1: 0xA1 ...
    byte[] views = ScriptIntegrity.languageViews(Map.of(Language.V2, new long[] {1, 2}));
    assertArrayEquals(hex("A1 01 82 01 02"), views);
  }

  @Test
  void v3DirectDefiniteArray() {
    // V3: key = bare tag 0x02.
    byte[] views = ScriptIntegrity.languageViews(Map.of(Language.V3, new long[] {1, 2}));
    assertArrayEquals(hex("A1 02 82 01 02"), views);
  }

  @Test
  void v1DoubleBaggedIndefiniteArray() {
    // V1: key = bstr(0x00) = 0x41 0x00; value = bstr(indef-array 0x9F 01 02 0xFF) = 0x44 9F 01 02
    // FF.
    byte[] views = ScriptIntegrity.languageViews(Map.of(Language.V1, new long[] {1, 2}));
    assertArrayEquals(hex("A1 41 00 44 9F 01 02 FF"), views);
  }

  @Test
  void multipleLanguagesSortShortLexV2BeforeV1() {
    // V2 key 0x01 (1 byte) sorts before V1 key 0x41 0x00 (2 bytes) — shortLex (shorter first).
    Map<Language, long[]> models = new LinkedHashMap<>();
    models.put(
        Language.V1, new long[] {1, 2}); // insert V1 first to prove sort, not insertion order
    models.put(Language.V2, new long[] {1, 2});
    byte[] views = ScriptIntegrity.languageViews(models);
    assertArrayEquals(hex("A2 01 82 01 02 41 00 44 9F 01 02 FF"), views);
  }

  @Test
  void emptyViewSetIsEmptyCborMap() {
    assertArrayEquals(hex("A0"), ScriptIntegrity.languageViews(Map.of()));
  }

  @Test
  void negativeCostParameterEncodesAsCborNint() {
    // -1 = CBOR nint 0x20. Definite array [-1] = 0x81 0x20.
    byte[] views = ScriptIntegrity.languageViews(Map.of(Language.V2, new long[] {-1}));
    assertArrayEquals(hex("A1 01 81 20"), views);
  }

  @Test
  void multiByteCostParameterEncoding() {
    // 1_000_000 = 0x0F4240 → CBOR uint 0x1A 00 0F 42 40. Array [1000000] = 0x81 1A 00 0F 42 40.
    byte[] views = ScriptIntegrity.languageViews(Map.of(Language.V2, new long[] {1_000_000}));
    assertArrayEquals(hex("A1 01 81 1A 00 0F 42 40"), views);
  }

  @Test
  void absentCostModelEncodesAsNull() {
    // A language present with no cost model: V2 value = 0xF6 (null); V1 value = bstr(0xF6)=0x41 F6.
    byte[] v2 = ScriptIntegrity.languageViews(singleton(Language.V2, null));
    assertArrayEquals(hex("A1 01 F6"), v2);
    byte[] v1 = ScriptIntegrity.languageViews(singleton(Language.V1, null));
    assertArrayEquals(hex("A1 41 00 41 F6"), v1);
  }

  // ---- script_data_hash: preimage order + SNothing -------------------------------------------

  @Test
  void preimageConcatenatesRedeemersThenDatumsThenViews() {
    byte[] r = hex("AA");
    byte[] d = hex("BB BB");
    byte[] v = hex("CC CC CC");
    assertArrayEquals(hex("AA BB BB CC CC CC"), ScriptIntegrity.preimage(r, d, v));
  }

  @Test
  void emptyDatumsContributeZeroBytes() {
    // Empty datums are mempty (no bytes), NOT a 0x80 empty array.
    byte[] r = hex("AA");
    byte[] v = hex("A0");
    assertArrayEquals(hex("AA A0"), ScriptIntegrity.preimage(r, new byte[0], v));
    assertArrayEquals(hex("AA A0"), ScriptIntegrity.preimage(r, null, v));
  }

  @Test
  void allEmptyYieldsSNothing() {
    assertTrue(
        ScriptIntegrity.scriptDataHash(null, null, hex("A0")).isEmpty(),
        "no redeemers, datums, or views ⇒ absent script_data_hash (SNothing)");
    assertTrue(ScriptIntegrity.scriptDataHash(new byte[0], new byte[0], new byte[0]).isEmpty());
  }

  @Test
  void nonEmptyHashesThePreimageWithBlake2b256() {
    byte[] r = hex("A1 82 00 00 82 D8 79 80 82 00 00"); // a (shape-only) redeemers map
    byte[] views = ScriptIntegrity.languageViews(Map.of(Language.V3, new long[] {1, 2, 3}));
    Optional<byte[]> h = ScriptIntegrity.scriptDataHash(r, null, views);
    assertTrue(h.isPresent());
    assertEquals(32, h.get().length, "Blake2b-256 digest is 32 bytes");
    assertArrayEquals(
        Blake2b.hash256(ScriptIntegrity.preimage(r, null, views)),
        h.get(),
        "the hash is exactly Blake2b256 of the redeemers‖datums‖views preimage");
  }

  @Test
  void presenceOfAnyPieceProducesAHash() {
    // Even with no redeemers/datums, a non-empty language-view set means the field is present.
    byte[] views = ScriptIntegrity.languageViews(Map.of(Language.V2, new long[] {1}));
    assertTrue(ScriptIntegrity.scriptDataHash(null, null, views).isPresent());
  }

  private static Map<Language, long[]> singleton(Language lang, long[] params) {
    Map<Language, long[]> m = new LinkedHashMap<>();
    m.put(lang, params);
    return m;
  }

  // ---- SDH30-1: non-canonical definite-length empty arrays/maps --------------------------------
  // Pre-Conway historical transactions may encode an empty redeemer container with a 1/2/4/8-byte
  // length argument (ai 24..27) whose length bytes are all zero (Alonzo/Tx.hs:302-329).

  @Test
  void sdh30_1_canonicalEmptyContainers() {
    assertTrue(ScriptIntegrity.isEmptyContainer(hex("80")));
    assertTrue(ScriptIntegrity.isEmptyContainer(hex("A0")));
    assertTrue(ScriptIntegrity.isEmptyContainer(hex("9F FF")));
    assertTrue(ScriptIntegrity.isEmptyContainer(hex("BF FF")));
  }

  @Test
  void sdh30_1_longFormEmptyArraysAreEmpty() {
    assertTrue(ScriptIntegrity.isEmptyContainer(hex("98 00")), "0x9800: array(0) one-byte");
    assertTrue(ScriptIntegrity.isEmptyContainer(hex("99 00 00")), "0x990000: array(0) two-byte");
    assertTrue(
        ScriptIntegrity.isEmptyContainer(hex("9A 00 00 00 00")), "array(0) four-byte length");
    assertTrue(
        ScriptIntegrity.isEmptyContainer(hex("9B 00 00 00 00 00 00 00 00")),
        "array(0) eight-byte length");
  }

  @Test
  void sdh30_1_longFormEmptyMapsAreEmpty() {
    assertTrue(ScriptIntegrity.isEmptyContainer(hex("B8 00")), "0xB800: map(0) one-byte");
    assertTrue(ScriptIntegrity.isEmptyContainer(hex("B9 00 00")), "map(0) two-byte");
    assertTrue(ScriptIntegrity.isEmptyContainer(hex("BA 00 00 00 00")), "map(0) four-byte length");
    assertTrue(
        ScriptIntegrity.isEmptyContainer(hex("BB 00 00 00 00 00 00 00 00")),
        "map(0) eight-byte length");
  }

  @Test
  void sdh30_1_nonEmptyLongFormsAreNotEmpty() {
    assertFalse(
        ScriptIntegrity.isEmptyContainer(hex("98 01 00")), "0x980100: array(1) followed by 0x00");
    assertFalse(ScriptIntegrity.isEmptyContainer(hex("98 01")), "array(1), no content");
    assertFalse(ScriptIntegrity.isEmptyContainer(hex("99 00 01")), "length bytes not all zero");
    assertFalse(ScriptIntegrity.isEmptyContainer(hex("B8 01")), "map(1), no content");
    assertFalse(ScriptIntegrity.isEmptyContainer(hex("80 80")), "trailing byte after 0x80");
    assertFalse(
        ScriptIntegrity.isEmptyContainer(hex("1B 00 00 00 00 00 00 00 00")),
        "uint, not a container");
  }

  @Test
  void sdh30_1_longFormEmptyRedeemersHashAbsent() {
    // An empty redeemer container in long form still means "no redeemers": no script_data_hash.
    assertTrue(
        ScriptIntegrity.scriptDataHash(hex("A1 05 98 00"), Set.of(), CostModels.EMPTY, 8).isEmpty(),
        "witness set {5: h'9800'} carries no redeemer entries");
    assertTrue(
        ScriptIntegrity.scriptDataHash(hex("A1 05 B8 00"), Set.of(), CostModels.EMPTY, 8).isEmpty(),
        "witness set {5: h'B800'} carries no redeemer entries");
  }
}
