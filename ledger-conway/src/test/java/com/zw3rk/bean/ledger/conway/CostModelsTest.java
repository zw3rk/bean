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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** Spec for {@link CostModels}: decode the Conway cost_models map + value-type semantics (A1). */
final class CostModelsTest {

  /** Conway cost_models map {@code { language : [int...] }}. */
  private static byte[] costModelsCbor(Map<Integer, long[]> byLang) {
    CborWriter w = new CborWriter().writeMapHeader(byLang.size());
    for (Map.Entry<Integer, long[]> e : byLang.entrySet()) {
      w.writeUInt(e.getKey()).writeArrayHeader(e.getValue().length);
      for (long v : e.getValue()) {
        w.writeInt(v);
      }
    }
    return w.toByteArray();
  }

  private static CostModels decode(byte[] cbor) {
    return CostModels.decode(new CborReader(MemorySegment.ofArray(cbor)));
  }

  @Test
  void decodesAllThreeLanguagesWithTheirFlatVectors() {
    CostModels cm =
        decode(
            costModelsCbor(
                Map.of(
                    CostModels.PLUTUS_V1, new long[] {1, 2, 3},
                    CostModels.PLUTUS_V2, new long[] {10, 20},
                    CostModels.PLUTUS_V3, new long[] {100, 200, 300, 400})));
    assertFalse(cm.isEmpty());
    assertArrayEquals(new long[] {1, 2, 3}, cm.forLanguage(CostModels.PLUTUS_V1).orElseThrow());
    assertArrayEquals(new long[] {10, 20}, cm.forLanguage(CostModels.PLUTUS_V2).orElseThrow());
    assertArrayEquals(
        new long[] {100, 200, 300, 400}, cm.forLanguage(CostModels.PLUTUS_V3).orElseThrow());
    assertTrue(cm.forLanguage(7).isEmpty(), "absent language → empty");
  }

  @Test
  void decodesAnEmptyMapAsEmpty() {
    CostModels cm = decode(costModelsCbor(Map.of()));
    assertTrue(cm.isEmpty());
    assertEquals(CostModels.EMPTY, cm);
  }

  @Test
  void decodesIndefiniteLengthCostVectors() {
    // Regression: real Conway snapshots encode each language's cost vector as an INDEFINITE-length
    // array (0x9f … 0xff), not a fixed-count array. A definite-only decode threw
    // NegativeArraySizeException on the readArrayHeader() == -1 sentinel. Cover both the inner
    // array and the outer map being indefinite.
    // definite map(1) { 0 : indefinite-array[1,2,3] }
    byte[] indefArray = {(byte) 0xA1, 0x00, (byte) 0x9F, 0x01, 0x02, 0x03, (byte) 0xFF};
    CostModels a = decode(indefArray);
    assertArrayEquals(new long[] {1, 2, 3}, a.forLanguage(CostModels.PLUTUS_V1).orElseThrow());
    // indefinite map { 1 : indefinite-array[10,20] } (both containers indefinite)
    byte[] indefBoth = {(byte) 0xBF, 0x01, (byte) 0x9F, 0x0A, 0x14, (byte) 0xFF, (byte) 0xFF};
    CostModels b = decode(indefBoth);
    assertArrayEquals(new long[] {10, 20}, b.forLanguage(CostModels.PLUTUS_V2).orElseThrow());
  }

  @Test
  void valuesMayBeSignedPerTheCddl() {
    // The CDDL types cost-model entries as `int`; decode must accept a negative (read signed).
    CostModels cm = decode(costModelsCbor(Map.of(CostModels.PLUTUS_V1, new long[] {-1, 0, 5})));
    assertArrayEquals(new long[] {-1, 0, 5}, cm.forLanguage(CostModels.PLUTUS_V1).orElseThrow());
  }

  @Test
  void canonicalEncodingRoundTripsInLanguageOrder() {
    CostModels models =
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V3, new long[] {30, -31},
                CostModels.PLUTUS_V1, new long[] {10, 11}));
    Map<Integer, long[]> canonical = new LinkedHashMap<>();
    canonical.put(CostModels.PLUTUS_V1, new long[] {10, 11});
    canonical.put(CostModels.PLUTUS_V3, new long[] {30, -31});

    assertEquals(models, decode(models.encodeCbor()));
    assertArrayEquals(costModelsCbor(canonical), models.encodeCbor());
  }

  @Test
  void isAValueTypeWithDeepEqualityAndDefensiveCopies() {
    CostModels a = decode(costModelsCbor(Map.of(CostModels.PLUTUS_V2, new long[] {9, 8, 7})));
    CostModels b = decode(costModelsCbor(Map.of(CostModels.PLUTUS_V2, new long[] {9, 8, 7})));
    assertEquals(a, b, "equal contents ⇒ equal value (deep, not identity)");
    assertEquals(a.hashCode(), b.hashCode());
    assertNotEquals(a, decode(costModelsCbor(Map.of(CostModels.PLUTUS_V2, new long[] {9, 8, 6}))));
    // Mutating a returned copy must not corrupt the stored vector.
    long[] copy = a.forLanguage(CostModels.PLUTUS_V2).orElseThrow();
    copy[0] = 0xDEAD;
    assertArrayEquals(new long[] {9, 8, 7}, a.forLanguage(CostModels.PLUTUS_V2).orElseThrow());
  }

  /**
   * Real-data crosscheck (A1 acceptance): the deployed cost_models of a local Conway snapshot
   * decode for every Plutus language with plausible param counts. Gated on a local snapshot being
   * present (skips in CI / a bare checkout). This is the precursor to A3's byte-exact vs variant-E
   * cross-check.
   */
  @Test
  void decodesTheDeployedCostModelsOfALocalConwaySnapshot() throws IOException {
    Optional<Path> state = findLocalSnapshotState();
    Assumptions.assumeTrue(
        state.isPresent(), "no local snapshot state — skipping the real-data crosscheck");
    CostModels cm = SnapshotLoader.loadProtocolParams(Files.readAllBytes(state.get())).costModels();
    assertFalse(cm.isEmpty(), "a Conway snapshot carries deployed cost models");
    // Conway has all three Plutus languages deployed; each flat vector is sizeable (V1≈166,
    // V2≈175, V3≈233) — assert presence + a generous lower bound (exact counts are A2/A3's job).
    for (int lang : new int[] {CostModels.PLUTUS_V1, CostModels.PLUTUS_V2, CostModels.PLUTUS_V3}) {
      long[] v =
          cm.forLanguage(lang).orElseThrow(() -> new AssertionError("missing language " + lang));
      assertTrue(
          v.length > 100, "language " + lang + " cost vector implausibly short: " + v.length);
    }
  }

  // ---- NDC-G4: a duplicate language key is malformed -------------------------------------------
  // Upstream reads cost_models as a Map, where a repeated key cannot occur; silently keeping the
  // last vector would bless a body the network refuses.

  @Test
  void duplicateLanguageKeyInDefiniteMapThrows() {
    byte[] cbor =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeInt(10)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeInt(20)
            .toByteArray();
    CborException e =
        assertThrows(CborException.class, () -> decode(cbor), "language 1 occurs twice");
    assertTrue(e.getMessage().contains("duplicate language key"));
  }

  @Test
  void duplicateLanguageKeyInIndefiniteMapThrows() {
    byte[] cbor =
        new CborWriter()
            .beginIndefiniteMap()
            .writeUInt(2)
            .writeArrayHeader(1)
            .writeInt(10)
            .writeUInt(2)
            .writeArrayHeader(1)
            .writeInt(20)
            .writeBreak()
            .toByteArray();
    assertThrows(CborException.class, () -> decode(cbor), "language 2 occurs twice");
  }

  @Test
  void distinctLanguageKeysStillDecode() {
    CostModels cm = decode(costModelsCbor(Map.of(1, new long[] {10}, 2, new long[] {20})));
    assertEquals(10L, cm.forLanguage(1).orElseThrow()[0]);
    assertEquals(20L, cm.forLanguage(2).orElseThrow()[0]);
  }

  /** Walk up from the test CWD to a repo root, then probe the known local snapshot dirs. */
  private static Optional<Path> findLocalSnapshotState() throws IOException {
    for (Path root = Path.of("").toAbsolutePath(); root != null; root = root.getParent()) {
      for (String net : new String[] {"preview", "preprod"}) {
        Path ledger = root.resolve("db").resolve(net).resolve("db").resolve("ledger");
        if (Files.isDirectory(ledger)) {
          try (var dirs = Files.list(ledger)) {
            Optional<Path> st =
                dirs.map(d -> d.resolve("state")).filter(Files::isRegularFile).findFirst();
            if (st.isPresent()) {
              return st;
            }
          }
        }
      }
    }
    return Optional.empty();
  }
}
