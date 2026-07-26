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
package com.zw3rk.bean.diagnostics.internal.phase2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The end-to-end byte-exact gate for the koios-table slimming (task #128): the <b>live, slimmed</b>
 * {@link EpochCostModelTable} — whose authoritative segments are now string references resolved
 * from {@link AuthoritativeCostModels} (cardano-playground genesis / plutus variant flatten), with
 * only the historical V1/V2 residue still inline — must reproduce the <b>original koios ground
 * truth</b> (the frozen full-inline oracle) byte-exactly at <b>every change point</b>, for both
 * networks.
 *
 * <p>This is the decisive proof that the slimming did not change any value: the soak phase-2's
 * per-epoch cost model is identical to what the original full koios table fed it. The frozen oracle
 * ({@code cost-model/koios-oracle/<net>-koios-ground-truth.json}) is a verbatim copy of the
 * original tables before any vector was replaced by a reference.
 */
final class SlimmedCostModelTableEqualsKoiosOracleTest {

  @Test
  void preprodSlimmedTableEqualsKoiosOracleAtEveryChangePoint() {
    assertSlimmedEqualsOracle("preprod");
  }

  @Test
  void previewSlimmedTableEqualsKoiosOracleAtEveryChangePoint() {
    assertSlimmedEqualsOracle("preview");
  }

  private static void assertSlimmedEqualsOracle(String network) {
    EpochCostModelTable slim = EpochCostModelTable.forNetwork(network);
    assertNotNull(slim, "the slimmed " + network + " table loads (refs resolve)");
    List<long[][]> oracle = oracleSegments(network); // [from, [v1?, v2?, v3?]]
    long[] fromEpochs = oracleFromEpochs(network);
    EpochSchedule schedule = EpochSchedule.forNetwork(network);
    assertEquals(
        oracle.size(),
        slim.segmentCount(),
        network + ": slimmed segment count matches the koios oracle");

    for (int s = 0; s < oracle.size(); s++) {
      long epoch = fromEpochs[s];
      long slot = schedule.firstSlotOf(epoch) + 1;
      CostModels live = slim.forSlot(slot).costModels();
      long[][] truth = oracle.get(s);
      assertVector(network, epoch, "PlutusV1", truth[0], live, CostModels.PLUTUS_V1);
      assertVector(network, epoch, "PlutusV2", truth[1], live, CostModels.PLUTUS_V2);
      assertVector(network, epoch, "PlutusV3", truth[2], live, CostModels.PLUTUS_V3);
    }
  }

  private static void assertVector(
      String net, long epoch, String name, long[] expected, CostModels live, int langId) {
    if (expected == null) {
      assertTrue(
          live.forLanguage(langId).isEmpty(),
          net + " e" + epoch + ": " + name + " absent as in koios");
      return;
    }
    assertArrayEquals(
        expected,
        live.forLanguage(langId).orElseThrow(),
        net + " e" + epoch + ": slimmed " + name + " == koios oracle byte-exact");
  }

  // ── frozen koios oracle (the original full-inline tables) ─────────────────────

  private static long[] oracleFromEpochs(String network) {
    List<?> entries = oracleEntries(network);
    long[] out = new long[entries.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = ((Number) ((Map<?, ?>) entries.get(i)).get("effectiveFromEpoch")).longValue();
    }
    return out;
  }

  /** Per segment: {V1, V2, V3} (any null if absent), in segment order. */
  private static List<long[][]> oracleSegments(String network) {
    List<?> entries = oracleEntries(network);
    java.util.List<long[][]> out = new java.util.ArrayList<>();
    for (Object o : entries) {
      Map<?, ?> cm = (Map<?, ?>) ((Map<?, ?>) o).get("costModels");
      out.add(
          new long[][] {arr(cm.get("PlutusV1")), arr(cm.get("PlutusV2")), arr(cm.get("PlutusV3"))});
    }
    return out;
  }

  private static long[] arr(Object v) {
    if (!(v instanceof List<?> list)) {
      return null;
    }
    long[] out = new long[list.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = ((Number) list.get(i)).longValue();
    }
    return out;
  }

  private static List<?> oracleEntries(String network) {
    String resource = "/cost-model/koios-oracle/" + network + "-koios-ground-truth.json";
    try (InputStream in =
        SlimmedCostModelTableEqualsKoiosOracleTest.class.getResourceAsStream(resource)) {
      assertNotNull(in, "frozen koios oracle present: " + resource);
      String json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
      return (List<?>) ((Map<?, ?>) DiagnosticsJson.parse(json)).get("epochCostModels");
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }
}
