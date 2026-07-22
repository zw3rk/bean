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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.relay.NetworkForkMain.ForkStatus;
import com.zw3rk.bean.node.relay.NetworkForkMain.ForkVerdict;
import com.zw3rk.bean.node.relay.RelayFleetHealthMain.HealthRow;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link NetworkForkMain#classifyProducer} is the pure verdict function behind {@code am-i-forked}:
 * given our producer's own probed tip and a set of reference probes from the wider network, decide
 * whether the producer is on the network's branch (AGREED), genuinely split from it (FORKED),
 * forging ahead of everything the network shows — the leios-512 private-fork signature (AHEAD),
 * merely lagging (BEHIND), or the answer can't be determined (UNKNOWN). No network I/O; every case
 * is a plain {@link HealthRow} fixture, mirroring {@code RelayForkDetectionTest}'s fixture style.
 */
final class NetworkForkMainTest {

  private static final String HASH_A =
      "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
  private static final String HASH_B =
      "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
  private static final String HASH_C =
      "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc";

  // --- AGREED ------------------------------------------------------------------

  @Test
  void producerOnABlockTheNetworkAlsoHoldsIsAgreed() {
    HealthRow producer = reachable("producer", 1000L, HASH_A);
    List<HealthRow> network = List.of(reachable("ref1", 1000L, HASH_A));

    ForkVerdict v = NetworkForkMain.classifyProducer(producer, network);

    assertEquals(ForkStatus.AGREED, v.status());
    assertEquals(1000L, v.producerBlockNo());
    assertEquals(HASH_A, v.producerHash());
    assertEquals(1000L, v.networkMaxBlockNo());
  }

  // --- FORKED --------------------------------------------------------------------

  @Test
  void sameHeightDifferentHashIsForked() {
    HealthRow producer = reachable("producer", 1000L, HASH_A);
    List<HealthRow> network = List.of(reachable("ref1", 1000L, HASH_B));

    ForkVerdict v = NetworkForkMain.classifyProducer(producer, network);

    assertEquals(ForkStatus.FORKED, v.status());
    assertTrue(v.detail().contains("1000"), "detail names the conflicting height: " + v.detail());
    assertTrue(v.detail().contains(HASH_A), "detail names the producer's hash: " + v.detail());
    assertTrue(v.detail().contains(HASH_B), "detail names the network's hash: " + v.detail());
  }

  // --- AHEAD (the leios-512 private-fork signature) -----------------------------

  @Test
  void producerStrictlyAboveEveryReferenceIsAhead() {
    HealthRow producer = reachable("producer", 1005L, HASH_A);
    List<HealthRow> network =
        List.of(reachable("ref1", 1000L, HASH_B), reachable("ref2", 998L, HASH_C));

    ForkVerdict v = NetworkForkMain.classifyProducer(producer, network);

    assertEquals(ForkStatus.AHEAD, v.status());
    assertEquals(1000L, v.networkMaxBlockNo());
    assertTrue(v.detail().contains("⚠"), "detail carries the ⚠ private-fork warning symbol");
    assertTrue(
        v.detail().toLowerCase().contains("private fork"),
        "detail names the private-fork risk: " + v.detail());
  }

  // --- BEHIND --------------------------------------------------------------------

  @Test
  void producerBelowNetworkMaxWithNoSameHeightReferenceIsBehind() {
    HealthRow producer = reachable("producer", 900L, HASH_A);
    List<HealthRow> network = List.of(reachable("ref1", 1000L, HASH_B));

    ForkVerdict v = NetworkForkMain.classifyProducer(producer, network);

    assertEquals(ForkStatus.BEHIND, v.status());
    assertEquals(1000L, v.networkMaxBlockNo());
  }

  // --- UNKNOWN ---------------------------------------------------------------------

  @Test
  void unreachableProducerIsUnknown() {
    HealthRow producer = unreachable("producer");
    List<HealthRow> network = List.of(reachable("ref1", 1000L, HASH_A));

    ForkVerdict v = NetworkForkMain.classifyProducer(producer, network);

    assertEquals(ForkStatus.UNKNOWN, v.status());
    assertTrue(v.detail().contains("producer unreachable"));
  }

  @Test
  void emptyNetworkListIsUnknown() {
    HealthRow producer = reachable("producer", 1000L, HASH_A);

    ForkVerdict v = NetworkForkMain.classifyProducer(producer, List.of());

    assertEquals(ForkStatus.UNKNOWN, v.status());
    assertTrue(v.detail().contains("no reachable network reference"));
  }

  @Test
  void allUnreachableNetworkRowsIsUnknown() {
    HealthRow producer = reachable("producer", 1000L, HASH_A);
    List<HealthRow> network = List.of(unreachable("ref1"), unreachable("ref2"));

    ForkVerdict v = NetworkForkMain.classifyProducer(producer, network);

    assertEquals(ForkStatus.UNKNOWN, v.status());
    assertTrue(v.detail().contains("no reachable network reference"));
  }

  // --- precedence: FORKED beats every other signal --------------------------------

  @Test
  void forkedTakesPrecedenceOverAheadWhenAConflictingRefSitsAtTheProducersHeight() {
    // The producer is numerically "above" refLower (998 < 1000), which — if the implementation
    // computed networkMax from only the non-conflicting rows — would look like AHEAD. But
    // refSameHeight sits at the producer's own height with a DIFFERENT hash: that is a real fork
    // and must win, regardless of what the height comparison alone would suggest.
    HealthRow producer = reachable("producer", 1000L, HASH_A);
    List<HealthRow> network =
        List.of(reachable("refLower", 998L, HASH_C), reachable("refSameHeight", 1000L, HASH_B));

    ForkVerdict v = NetworkForkMain.classifyProducer(producer, network);

    assertEquals(
        ForkStatus.FORKED, v.status(), "a same-height hash conflict must win over AHEAD/BEHIND");
    assertTrue(v.detail().contains("1000"));
  }

  @Test
  void forkedTakesPrecedenceOverAgreedWhenReferencesDisagreeAtTheProducersHeight() {
    // Two references disagree with each other at the producer's own height: one happens to match
    // the producer's hash (would look like AGREED in isolation), the other conflicts. The conflict
    // is the more important signal — a real fork exists even though *some* reference agrees.
    HealthRow producer = reachable("producer", 1000L, HASH_A);
    List<HealthRow> network =
        List.of(reachable("refAgrees", 1000L, HASH_A), reachable("refConflicts", 1000L, HASH_B));

    ForkVerdict v = NetworkForkMain.classifyProducer(producer, network);

    assertEquals(
        ForkStatus.FORKED, v.status(), "a same-height hash conflict must win over an agreeing ref");
  }

  // --- fixtures --------------------------------------------------------------------

  private static HealthRow reachable(String region, long blockNo, String hash) {
    return new HealthRow(
        region, "preview", true, 14, blockNo, hash, blockNo, -1L, false, -1, 1L, "");
  }

  private static HealthRow unreachable(String region) {
    return new HealthRow(region, "preview", false, 0, -1L, "", -1L, -1L, false, -1, 1L, "");
  }
}
