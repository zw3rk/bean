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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.node.mithril.MithrilJson;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The decisive byte-exact gate (task #128 step 4): the per-epoch Plutus cost-model vectors {@link
 * AuthoritativeCostModels} assembles from <b>authoritative upstream sources</b> (cardano-playground
 * genesis + the IntersectMBO/plutus semantics-variant JSONs) must equal the <b>koios ground
 * truth</b> at every change point where an authoritative source covers them — so the koios tables
 * can drop those vectors.
 *
 * <p>The oracle is a <b>frozen copy</b> of the original (pre-slim) koios per-epoch tables, kept as
 * a test fixture ({@code cost-model/koios-oracle/<net>-koios-ground-truth.json}) so this gate stays
 * meaningful after the live {@link EpochCostModelTable} tables are slimmed to reference the
 * authoritative sources. The koios capture (per the original tables' provenance) is the byte-exact
 * on-chain {@code cost_models} per epoch — the ground truth.
 *
 * <p>Coverage proven byte-exact here (per network, at every change point):
 *
 * <ul>
 *   <li>Alonzo V1 (166) ← cardano-playground {@code alonzo-genesis.json} — preprod e7 / preview e0
 *   <li>Conway V3-251 ← cardano-playground {@code conway-genesis.json} — preprod e163 / preview
 *       e646
 *   <li>V3-297 (the intra-pv9 growth) ← conway-genesis-251 ++ variant-E[251:297] — preprod e180 /
 *       preview e736
 *   <li>vanRossem V1/V2 (332) ← plutus variant-D flatten — preprod e289 / preview e1270
 *   <li>vanRossem V3 (350) ← plutus variant-E flatten — preprod e289 / preview e1270
 * </ul>
 *
 * <p>And the <b>honest residue</b>: the test enumerates every koios vector NOT matched by any
 * authoritative source and asserts it is exactly the documented set of genuinely historical
 * (version-pinned) intra-Babbage / Conway-pv9 V1/V2 vectors — the vectors no current upstream
 * source carries, which therefore stay in the slimmed koios tables.
 */
final class AuthoritativeCostModelsTest {

  // ── 1. each authoritative source reproduces the koios vector byte-exact ──────

  @Test
  void alonzoV1MatchesKoiosAtTheAlonzoHardFork() {
    // preprod e7 (Alonzo HF) and preview e0 (Preview launched in Alonzo) both carry the same Alonzo
    // PlutusV1 — and cardano-playground's alonzo-genesis.json flattens to exactly it.
    assertArrayEquals(
        koiosVector("preprod", 7, "PlutusV1"),
        AuthoritativeCostModels.alonzoV1ForNetwork("preprod"),
        "preprod e7: alonzo-genesis V1 == koios");
    assertArrayEquals(
        koiosVector("preview", 0, "PlutusV1"),
        AuthoritativeCostModels.alonzoV1ForNetwork("preview"),
        "preview e0: alonzo-genesis V1 == koios");
  }

  @Test
  void conwayV3InitialMatchesKoiosAtTheChangHardFork() {
    assertArrayEquals(
        koiosVector("preprod", 163, "PlutusV3"),
        AuthoritativeCostModels.conwayV3Initial("preprod"),
        "preprod e163: conway-genesis V3-251 == koios");
    assertArrayEquals(
        koiosVector("preview", 646, "PlutusV3"),
        AuthoritativeCostModels.conwayV3Initial("preview"),
        "preview e646: conway-genesis V3-251 == koios");
  }

  @Test
  void v3Growth297MatchesKoiosAtTheIntraPv9Growth() {
    assertArrayEquals(
        koiosVector("preprod", 180, "PlutusV3"),
        AuthoritativeCostModels.v3Growth297ForNetwork("preprod"),
        "preprod e180: conway-genesis-251 ++ variantE[251:297] == koios V3-297");
    assertArrayEquals(
        koiosVector("preview", 736, "PlutusV3"),
        AuthoritativeCostModels.v3Growth297ForNetwork("preview"),
        "preview e736: V3 growth 297 == koios");
  }

  @Test
  void vanRossemMatchesKoiosAtThePv11Coefficients() {
    // preprod e289 / preview e1270 — the vanRossem builtin coefficients (V1/V2 332, V3 350).
    for (var nv : List.of(new long[] {0, 289}, new long[] {1, 1270})) {
      String net = nv[0] == 0 ? "preprod" : "preview";
      int epoch = (int) nv[1];
      assertArrayEquals(
          koiosVector(net, epoch, "PlutusV1"),
          AuthoritativeCostModels.VAN_ROSSEM_V1,
          net + " e" + epoch + ": variant-D V1 flatten == koios vanRossem V1");
      assertArrayEquals(
          koiosVector(net, epoch, "PlutusV2"),
          AuthoritativeCostModels.VAN_ROSSEM_V2,
          net + " e" + epoch + ": variant-D V2 flatten == koios vanRossem V2");
      assertArrayEquals(
          koiosVector(net, epoch, "PlutusV3"),
          AuthoritativeCostModels.VAN_ROSSEM_V3,
          net + " e" + epoch + ": variant-E V3 flatten == koios vanRossem V3");
    }
  }

  @Test
  void refResolverMatchesTheDirectAccessors() {
    // The "<lang>Ref" indirection the slimmed table uses resolves to the same vectors.
    assertArrayEquals(
        AuthoritativeCostModels.alonzoV1ForNetwork("preprod"),
        AuthoritativeCostModels.forRef(AuthoritativeCostModels.REF_ALONZO_V1, "preprod"));
    assertArrayEquals(
        AuthoritativeCostModels.conwayV3Initial("preview"),
        AuthoritativeCostModels.forRef(AuthoritativeCostModels.REF_CONWAY_V3, "preview"));
    assertArrayEquals(
        AuthoritativeCostModels.v3Growth297ForNetwork("preprod"),
        AuthoritativeCostModels.forRef(AuthoritativeCostModels.REF_V3_GROWTH_297, "preprod"));
    assertArrayEquals(
        AuthoritativeCostModels.VAN_ROSSEM_V1,
        AuthoritativeCostModels.forRef(AuthoritativeCostModels.REF_VAN_ROSSEM_V1, "preprod"));
    assertArrayEquals(
        AuthoritativeCostModels.VAN_ROSSEM_V2,
        AuthoritativeCostModels.forRef(AuthoritativeCostModels.REF_VAN_ROSSEM_V2, "preview"));
    assertArrayEquals(
        AuthoritativeCostModels.VAN_ROSSEM_V3,
        AuthoritativeCostModels.forRef(AuthoritativeCostModels.REF_VAN_ROSSEM_V3, "preprod"));
  }

  // ── 2. the honest residue: what the authoritative sources do NOT cover ───────

  @Test
  void theKoiosResidueIsExactlyTheHistoricalV1V2Vectors() {
    // Walk every (network, change-point, language) koios vector; classify each as covered by an
    // authoritative source or not. The UNCOVERED entries must be exactly the genuinely historical
    // (version-pinned) intra-Babbage / Conway-pv9 V1/V2 vectors — the documented irreducible koios
    // residue. A run-length segment that REPEATS an earlier (still uncovered) V1/V2 — e.g. the
    // V3-growth segment preprod e180 / preview e736 carries the same Conway-pv9 V1/V2 as e163/e646,
    // since only V3 changed there — is the same residue vector, so it is listed by its FIRST
    // occurrence only (dedup by content). If a NEW residue vector appears (or a covered one
    // drifts),
    // this fails.
    List<String> residue = new ArrayList<>();
    List<long[]> seenResidue = new ArrayList<>();
    for (String net : List.of("preprod", "preview")) {
      for (Segment seg : segments(net)) {
        for (String lang : List.of("PlutusV1", "PlutusV2", "PlutusV3")) {
          long[] koios = seg.costModels.get(lang);
          if (koios == null) {
            continue; // language absent at this epoch
          }
          if (coveredByAuthoritative(net, koios, lang)) {
            continue;
          }
          if (seenResidue.stream().anyMatch(s -> java.util.Arrays.equals(s, koios))) {
            continue; // a run-length repeat of an already-listed residue vector
          }
          seenResidue.add(koios);
          residue.add(net + " e" + seg.fromEpoch + " " + lang + " (len " + koios.length + ")");
        }
      }
    }
    // The expected residue is exactly SEVEN distinct historical V1/V2 vectors (dedup is by content
    // ACROSS networks, since preprod and preview share most of their historical cost models). The
    // preprod walk reaches them first; preview adds only its network-unique intra-pv8 V2:
    //   • Babbage-pv7 V1 + V2 (preprod e13 = preview e9, same bytes)
    //   • pv8 "Valentine" V1 + V2 (preprod e51 = preview e107, same bytes)
    //   • Conway-pv9 (Chang) V1 + V2 (preprod e163 = preview e646, same bytes)
    //   • preview-only intra-pv8 V2 (preview e22 — preprod has no analogue)
    // These are the vectors no current upstream source carries (the variant JSONs hold only the
    // latest defaults; cardano-ledger sources cost models as `costModelParamsForTesting`, not the
    // deployed values; the cardano-node bench fixtures are next-fork-leaning and don't isolate the
    // historical 175-length V2 states) — so they stay in the slimmed koios tables.
    List<String> expected =
        List.of(
            "preprod e13 PlutusV1 (len 166)", // Babbage-pv7 V1 (Vasil)
            "preprod e13 PlutusV2 (len 175)", // Babbage-pv7 V2
            "preprod e51 PlutusV1 (len 166)", // pv8 Valentine V1
            "preprod e51 PlutusV2 (len 175)", // pv8 Valentine V2
            "preprod e163 PlutusV1 (len 166)", // Conway-pv9 Chang V1
            "preprod e163 PlutusV2 (len 175)", // Conway-pv9 Chang V2
            "preview e22 PlutusV2 (len 175)"); // preview-only intra-pv8 V2
    assertEquals(
        expected,
        residue,
        "the koios residue must be exactly the historical V1/V2 vectors no upstream source"
            + " carries");
  }

  /**
   * Whether {@code koios} (a vector for {@code lang} on {@code net}) matches any authoritative
   * source.
   */
  private static boolean coveredByAuthoritative(String net, long[] koios, String lang) {
    return switch (lang) {
      case "PlutusV1" ->
          java.util.Arrays.equals(koios, AuthoritativeCostModels.alonzoV1ForNetwork(net))
              || java.util.Arrays.equals(koios, AuthoritativeCostModels.VAN_ROSSEM_V1);
      case "PlutusV2" -> java.util.Arrays.equals(koios, AuthoritativeCostModels.VAN_ROSSEM_V2);
      case "PlutusV3" ->
          java.util.Arrays.equals(koios, AuthoritativeCostModels.conwayV3Initial(net))
              || java.util.Arrays.equals(koios, AuthoritativeCostModels.v3Growth297ForNetwork(net))
              || java.util.Arrays.equals(koios, AuthoritativeCostModels.VAN_ROSSEM_V3);
      default -> false;
    };
  }

  // ── the frozen koios ground-truth oracle (a copy of the original tables) ──────

  private record Segment(long fromEpoch, long throughEpoch, Map<String, long[]> costModels) {}

  /** Parse the frozen koios oracle JSON for {@code network} into run-length segments. */
  private static List<Segment> segments(String network) {
    String resource = "/cost-model/koios-oracle/" + network + "-koios-ground-truth.json";
    String json;
    try (InputStream in = AuthoritativeCostModelsTest.class.getResourceAsStream(resource)) {
      assertNotNull(in, "frozen koios oracle present: " + resource);
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
    Object root = MithrilJson.parse(json);
    List<?> entries = (List<?>) ((Map<?, ?>) root).get("epochCostModels");
    List<Segment> out = new ArrayList<>();
    for (Object o : entries) {
      Map<?, ?> e = (Map<?, ?>) o;
      long from = ((Number) e.get("effectiveFromEpoch")).longValue();
      long thru = ((Number) e.get("throughEpoch")).longValue();
      Map<?, ?> cm = (Map<?, ?>) e.get("costModels");
      Map<String, long[]> models = new java.util.LinkedHashMap<>();
      for (String lang : List.of("PlutusV1", "PlutusV2", "PlutusV3")) {
        if (cm.get(lang) instanceof List<?> list) {
          long[] v = new long[list.size()];
          for (int i = 0; i < v.length; i++) {
            v[i] = ((Number) list.get(i)).longValue();
          }
          models.put(lang, v);
        }
      }
      out.add(new Segment(from, thru, models));
    }
    return out;
  }

  /**
   * The frozen koios ground-truth vector for {@code lang} at the segment covering {@code epoch}.
   */
  private static long[] koiosVector(String network, long epoch, String lang) {
    Segment selected = null;
    for (Segment s : segments(network)) {
      if (s.fromEpoch <= epoch) {
        selected = s;
      }
    }
    assertNotNull(selected, "a koios segment covers " + network + " e" + epoch);
    long[] v = selected.costModels.get(lang);
    assertNotNull(v, network + " e" + epoch + " carries " + lang);
    return v;
  }
}
