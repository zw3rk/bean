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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/**
 * Pins bean's vendored per-language builtin-availability table against upstream.
 *
 * <p>The oracle here is deliberately <b>not</b> the resource file: the expected per-(language,
 * protocol version) sets are transcribed from upstream's own test, {@code
 * plutus-ledger-api/test/Spec/Versions.hs testPermittedBuiltins} at commit {@code
 * 252301cbb76fab8b764f26338e9c0682275b05a4}, which enumerates the batches that must deserialise for
 * each LL/PV pair and asserts every other builtin fails:
 *
 * <pre>
 *   PlutusV1: shelley/allegra/mary -> []; alonzo..plomin -> builtins1; newestPV -> allBuiltins
 *   PlutusV2: ..alonzo -> []; vasil -> b1+b2; valentine,chang -> +b3; plomin -> +b4b;
 *             newestPV -> allBuiltins
 *   PlutusV3: ..valentine -> []; chang -> b1+b2+b3+b4a+b4b; plomin -> +b5; newestPV -> allBuiltins
 * </pre>
 *
 * <p>At plutus 1.73.0.0 batch7 (tags 101-105) joins every language at {@code dijkstraPV} (12);
 * {@code vanRossemEnablesEveryCanonicalBuiltinInEveryLanguage} pins the 0-100 set at 11 and the
 * 0-105 set from 12 on.
 *
 * <p>and the batch→flat-tag ranges come from {@code Common/Versions.hs} batch1..batch6 read against
 * {@code PlutusCore.Default.Builtins}' {@code instance Flat DefaultFun} (the tag assignment itself
 * is separately pinned by {@code regression/Regression_builtin_flat_tags}).
 */
final class BuiltinAvailabilityTest {

  // ── upstream batch → flat tag ranges (Common/Versions.hs × instance Flat DefaultFun) ──────────

  private static final int[] BATCH1 = range(0, 50); // AddInteger .. MkNilPairData
  private static final int[] BATCH2 = range(51, 51); // SerialiseData
  private static final int[] BATCH3 = range(52, 53); // secp256k1 ECDSA + Schnorr
  private static final int[] BATCH4A = range(54, 72); // BLS12-381, Keccak_256, Blake2b_224
  private static final int[] BATCH4B = range(73, 74); // IntegerToByteString, ByteStringToInteger
  private static final int[] BATCH5 = range(75, 86); // bitwise + Ripemd_160
  private static final int[] BATCH6 = range(87, 100); // ExpModInteger .. ScaleValue
  private static final int[] BATCH7 = range(101, 105); // multiIndexArray .. dropPolicies

  /** Upstream PV aliases (Common/ProtocolVersions.hs). */
  private static final int SHELLEY = 2;

  private static final int ALLEGRA = 3;
  private static final int MARY = 4;
  private static final int ALONZO = 5;
  private static final int VASIL = 7;
  private static final int VALENTINE = 8;
  private static final int CHANG = 9;
  private static final int PLOMIN = 10;
  private static final int VAN_ROSSEM = 11;
  private static final int DIJKSTRA = 12;

  private static int[] range(int lo, int hi) {
    int[] out = new int[hi - lo + 1];
    for (int i = 0; i < out.length; i++) {
      out[i] = lo + i;
    }
    return out;
  }

  private static Set<Integer> tags(int[]... batches) {
    var out = new TreeSet<Integer>();
    for (int[] batch : batches) {
      for (int t : batch) {
        out.add(t);
      }
    }
    return out;
  }

  /** The tags {@link BuiltinAvailability#availableIn} reports, for comparison with the oracle. */
  private static Set<Integer> availableTags(PlutusLanguage language, int protocolMajor) {
    var out = new TreeSet<Integer>();
    for (UplcAst.BuiltinFunction b : BuiltinAvailability.availableIn(language, protocolMajor)) {
      out.add(b.index());
    }
    return out;
  }

  private static void expect(PlutusLanguage language, int pv, Set<Integer> expected) {
    assertEquals(
        expected, availableTags(language, pv), () -> language + " @PV" + pv + " availability");
  }

  // ── 1. the upstream testPermittedBuiltins matrix, LL by LL ───────────────────────────────────

  @Test
  void plutusV1MatchesUpstreamPermittedBuiltins() {
    Set<Integer> none = Set.of();
    for (int pv : new int[] {SHELLEY, ALLEGRA, MARY}) {
      expect(PlutusLanguage.PLUTUS_V1, pv, none);
    }
    // PlutusV1 gets batch1 at Alonzo and nothing more until van Rossem — NOT serialiseData, NOT
    // secp256k1, NOT BLS. This is the whole point of the finding: bean's V1 cost-model param order
    // over-includes those, so it can never serve as the availability oracle.
    for (int pv : new int[] {ALONZO, VASIL, VALENTINE, CHANG, PLOMIN}) {
      expect(PlutusLanguage.PLUTUS_V1, pv, tags(BATCH1));
    }
    expect(
        PlutusLanguage.PLUTUS_V1,
        VAN_ROSSEM,
        tags(BATCH1, BATCH2, BATCH3, BATCH4A, BATCH4B, BATCH5, BATCH6));
    expect(
        PlutusLanguage.PLUTUS_V1,
        DIJKSTRA,
        tags(BATCH1, BATCH2, BATCH3, BATCH4A, BATCH4B, BATCH5, BATCH6, BATCH7));
  }

  @Test
  void plutusV2MatchesUpstreamPermittedBuiltins() {
    for (int pv : new int[] {SHELLEY, ALLEGRA, MARY, ALONZO}) {
      expect(PlutusLanguage.PLUTUS_V2, pv, Set.of());
    }
    expect(PlutusLanguage.PLUTUS_V2, VASIL, tags(BATCH1, BATCH2));
    expect(PlutusLanguage.PLUTUS_V2, VALENTINE, tags(BATCH1, BATCH2, BATCH3));
    expect(PlutusLanguage.PLUTUS_V2, CHANG, tags(BATCH1, BATCH2, BATCH3));
    // Plomin adds batch4b (integerToByteString / byteStringToInteger) to V2 but NOT batch4a: the
    // BLS builtins reach PlutusV2 only at van Rossem, though PlutusV3 has had them since Chang.
    expect(PlutusLanguage.PLUTUS_V2, PLOMIN, tags(BATCH1, BATCH2, BATCH3, BATCH4B));
    expect(
        PlutusLanguage.PLUTUS_V2,
        VAN_ROSSEM,
        tags(BATCH1, BATCH2, BATCH3, BATCH4A, BATCH4B, BATCH5, BATCH6));
    expect(
        PlutusLanguage.PLUTUS_V2,
        DIJKSTRA,
        tags(BATCH1, BATCH2, BATCH3, BATCH4A, BATCH4B, BATCH5, BATCH6, BATCH7));
  }

  @Test
  void plutusV3MatchesUpstreamPermittedBuiltins() {
    for (int pv : new int[] {SHELLEY, ALLEGRA, MARY, ALONZO, VASIL, VALENTINE}) {
      expect(PlutusLanguage.PLUTUS_V3, pv, Set.of());
    }
    expect(PlutusLanguage.PLUTUS_V3, CHANG, tags(BATCH1, BATCH2, BATCH3, BATCH4A, BATCH4B));
    expect(
        PlutusLanguage.PLUTUS_V3, PLOMIN, tags(BATCH1, BATCH2, BATCH3, BATCH4A, BATCH4B, BATCH5));
    expect(
        PlutusLanguage.PLUTUS_V3,
        VAN_ROSSEM,
        tags(BATCH1, BATCH2, BATCH3, BATCH4A, BATCH4B, BATCH5, BATCH6));
    expect(
        PlutusLanguage.PLUTUS_V3,
        DIJKSTRA,
        tags(BATCH1, BATCH2, BATCH3, BATCH4A, BATCH4B, BATCH5, BATCH6, BATCH7));
  }

  // ── 2. structural properties upstream relies on ──────────────────────────────────────────────

  @Test
  void availabilityIsMonotoneWithinALanguage() {
    // Upstream Note [New builtins/language versions and protocol versions]: "after a feature is
    // introduced in a particular ledger language and protocol version, it remains present in the
    // same ledger language in all later protocol versions".
    for (PlutusLanguage language : PlutusLanguage.values()) {
      for (int pv = 2; pv < VAN_ROSSEM; pv++) {
        assertTrue(
            availableTags(language, pv).containsAll(availableTags(language, pv - 1)),
            language + ": PV" + pv + " must not withdraw anything available at PV" + (pv - 1));
      }
    }
  }

  @Test
  void vanRossemEnablesEveryCanonicalBuiltinInEveryLanguage() {
    // "All builtins are available in a given LL in a given PV. All builtins are available in all
    // LLs from `vanRossemPV` onwards." (Common/Versions.hs builtinsAvailableIn haddock.)
    Set<Integer> vanRossemAll = tags(BATCH1, BATCH2, BATCH3, BATCH4A, BATCH4B, BATCH5, BATCH6);
    assertEquals(101, vanRossemAll.size(), "canonical DefaultFun tags at the 252301c pin");
    Set<Integer> dijkstraAll =
        tags(BATCH1, BATCH2, BATCH3, BATCH4A, BATCH4B, BATCH5, BATCH6, BATCH7);
    assertEquals(106, dijkstraAll.size(), "canonical DefaultFun tags at plutus 1.73.0.0");
    for (PlutusLanguage language : PlutusLanguage.values()) {
      expect(language, VAN_ROSSEM, vanRossemAll);
      expect(language, DIJKSTRA, dijkstraAll); // batch7 joins at dijkstraPV
      expect(language, DIJKSTRA + 6, dijkstraAll); // and every later PV
    }
  }

  @Test
  void nonCanonicalSentinelBuiltinsAreNeverAvailable() {
    // The five *_AGGREGATE helpers are not DefaultFun members; they have no upstream flat tag and
    // therefore no availability row. They must never be reported available at any PV.
    for (UplcAst.BuiltinFunction b : UplcAst.BuiltinFunction.values()) {
      if (b.index() < 200) {
        continue;
      }
      for (PlutusLanguage language : PlutusLanguage.values()) {
        assertEquals(
            BuiltinAvailability.NEVER,
            BuiltinAvailability.introducedIn(b, language),
            b + " is not a canonical DefaultFun and must have no availability");
        assertFalse(BuiltinAvailability.isAvailable(b, language, Integer.MAX_VALUE), b.toString());
      }
    }
  }

  // ── 3. the table covers exactly bean's canonical tag set, with matching names ─────────────────

  @Test
  void tableCoversExactlyTheCanonicalTags() {
    var covered = new TreeSet<Integer>();
    for (int t : BuiltinAvailability.coveredTags()) {
      covered.add(t);
    }
    var canonical = new TreeSet<Integer>();
    for (UplcAst.BuiltinFunction b : UplcAst.BuiltinFunction.values()) {
      if (b.index() < 200) {
        canonical.add(b.index());
      }
    }
    assertEquals(
        canonical,
        covered,
        "the availability table must cover every canonical builtin tag and no others"
            + " — a missing row would fail-close a valid script");
  }

  @Test
  void tableNamesMatchTheBuiltinEnum() {
    // Cross-check the provenance column against bean's enum, so a mis-pasted row cannot silently
    // attribute one builtin's availability to another. Compared with separators stripped, because
    // bean's enum spells batch-1 bytestring builtins APPEND_BYTESTRING but batch-5 ones
    // AND_BYTE_STRING, while upstream writes AppendByteString / AndByteString for both.
    var byNormalisedName = new LinkedHashSet<String>();
    for (var e : BuiltinAvailability.upstreamNames().entrySet()) {
      UplcAst.BuiltinFunction b = UplcAst.BuiltinFunction.byIndex(e.getKey());
      assertEquals(
          normalise(e.getValue()),
          normalise(b.name()),
          "availability row for tag " + e.getKey() + " names the wrong builtin");
      assertTrue(byNormalisedName.add(normalise(e.getValue())), "duplicate name " + e.getValue());
    }
  }

  private static String normalise(String name) {
    return name.replace("_", "").toUpperCase(java.util.Locale.ROOT);
  }
}
