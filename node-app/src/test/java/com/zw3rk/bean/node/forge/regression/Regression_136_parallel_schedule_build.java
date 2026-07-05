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
package com.zw3rk.bean.node.forge.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.forge.LeadershipSchedule;
import com.zw3rk.bean.node.forge.LeadershipSchedule.PoolLeadershipInputs;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for forge lever L5 (#136): the off-forge-path {@link LeadershipSchedule#compute}
 * per-epoch VRF sweep is parallelized across a <b>bounded</b> worker pool (preprod's ~24.6 min
 * single-threaded build → ~3–4 min). Parallelizing it must be a <b>pure speedup</b>: the schedule
 * it produces has to be byte-identical to the single-threaded build.
 *
 * <p>The load-bearing invariant pinned here is <b>equivalence with the single-threaded build</b>:
 * the parallel build's leader-slot set <em>and</em> every retained VRF cert must equal the
 * single-threaded build's, bit-for-bit. A divergence would let a schedule elect (or fail to elect)
 * a slot the live forge decides differently, or hand back a wrong cert — surfacing here as a local
 * assertion failure instead of a live orphaned/missed block. (The bounded-pool invariant — that the
 * sweep never spawns unbounded threads — is pinned in {@code LeadershipScheduleParallelBoundTest},
 * co-located in the {@code forge} package where it can reach the internal pool seam.)
 */
final class Regression_136_parallel_schedule_build {

  private static final Ratio F = Ratio.of(1, 20); // realistic active-slot coefficient
  private static final long EPOCH = 7;

  private static byte[] seed(int b) {
    byte[] s = new byte[SodiumVrf.SEED_SIZE];
    for (int i = 0; i < s.length; i++) {
      s[i] = (byte) (b + i);
    }
    return s;
  }

  private static byte[] nonce(int b) {
    byte[] n = new byte[32];
    for (int i = 0; i < n.length; i++) {
      n[i] = (byte) (b + 7 * i);
    }
    return n;
  }

  /**
   * A synthetic multi-pool epoch: pool index 1 is σ=0 (must lead nothing), the rest lead sparsely.
   */
  private static List<PoolLeadershipInputs> syntheticPools() {
    List<byte[]> keys =
        List.of(
            SodiumVrf.keypairFromSeed(seed(10)).secretKey(),
            SodiumVrf.keypairFromSeed(seed(40)).secretKey(),
            SodiumVrf.keypairFromSeed(seed(90)).secretKey(),
            SodiumVrf.keypairFromSeed(seed(120)).secretKey());
    List<Ratio> sigmas = List.of(Ratio.of(1, 2), Ratio.ZERO, Ratio.of(1, 3), Ratio.of(1, 4));
    List<PoolLeadershipInputs> inputs = new ArrayList<>();
    for (int p = 0; p < keys.size(); p++) {
      inputs.add(new PoolLeadershipInputs(keys.get(p), sigmas.get(p)));
    }
    return inputs;
  }

  /**
   * Assert two builds of the same epoch are byte-identical: same leader-slot set, same ascending
   * pool order per slot, and byte-identical retained VRF certs. Returns the leader-pair count so
   * the caller can assert the synthetic epoch actually elected some slots (an empty comparison is
   * vacuous).
   */
  private static int assertIdentical(
      LeadershipSchedule reference, LeadershipSchedule other, byte[] eta, long from, long to) {
    assertEquals(
        reference.leaderSlotCount(),
        other.leaderSlotCount(),
        "both builds must find the same number of leader slots");
    int leaderPairs = 0;
    for (long slot = from; slot < to; slot++) {
      int[] a = reference.leadersAt(slot);
      int[] b = other.leadersAt(slot);
      // Same leaders, same ascending order (the disjoint-chunk merge must preserve assembly order).
      assertArrayEquals(a, b, "leader set must be identical at slot " + slot);
      for (int idx : a) {
        assertTrue(idx != 1, "the σ=0 pool (index 1) must never be scheduled (slot " + slot + ")");
        Optional<BlockForge.VrfCert> cr = reference.certFor(idx, slot, eta);
        Optional<BlockForge.VrfCert> co = other.certFor(idx, slot, eta);
        assertTrue(cr.isPresent() && co.isPresent(), "both builds cache the cert at slot " + slot);
        assertArrayEquals(
            cr.get().output(),
            co.get().output(),
            "cert output must be byte-identical (slot " + slot + ", pool " + idx + ")");
        assertArrayEquals(
            cr.get().proof(),
            co.get().proof(),
            "cert proof must be byte-identical (slot " + slot + ", pool " + idx + ")");
        leaderPairs++;
      }
    }
    return leaderPairs;
  }

  @Test
  void parallelBuildIsByteIdenticalToTheSingleThreadedBuild() {
    byte[] eta = nonce(3);
    List<PoolLeadershipInputs> inputs = syntheticPools();
    long from = 700;
    long to = 2000; // 1300 slots — spans several chunks so leader slots scatter across boundaries

    // parallelism=1 is the deterministic single-threaded reference (inline, no pool); the 4-worker
    // parallel build must reproduce it bit-for-bit.
    LeadershipSchedule serial = LeadershipSchedule.compute(EPOCH, from, to, eta, F, inputs, 1);
    LeadershipSchedule parallel = LeadershipSchedule.compute(EPOCH, from, to, eta, F, inputs, 4);

    int leaderPairs = assertIdentical(serial, parallel, eta, from, to);
    assertTrue(leaderPairs > 0, "the synthetic epoch must actually elect some leader slots");
  }

  @Test
  void aHugeWorkerRequestOverATinyRangeStaysIdenticalAndCannotOversplit() {
    // An absurd worker count must not change the result and must not oversplit past the slot count
    // (the pool caps at min(request, slots)) — proving the parallelism is a safe, bounded speedup.
    byte[] eta = nonce(8);
    List<PoolLeadershipInputs> inputs = syntheticPools();
    long from = 0;
    long to = 64;

    LeadershipSchedule serial = LeadershipSchedule.compute(EPOCH, from, to, eta, F, inputs, 1);
    LeadershipSchedule huge = LeadershipSchedule.compute(EPOCH, from, to, eta, F, inputs, 1000);
    assertIdentical(serial, huge, eta, from, to);
  }

  @Test
  void theDefaultParallelBuildMatchesTheSingleThreadedReference() {
    // The production entry point (default bounded parallelism) must also be byte-identical to the
    // single-threaded reference — whatever core count CI runs it on.
    byte[] eta = nonce(2);
    List<PoolLeadershipInputs> inputs = syntheticPools();
    long from = 500;
    long to = 1400;

    LeadershipSchedule serial = LeadershipSchedule.compute(EPOCH, from, to, eta, F, inputs, 1);
    LeadershipSchedule dflt = LeadershipSchedule.compute(EPOCH, from, to, eta, F, inputs);
    int leaderPairs = assertIdentical(serial, dflt, eta, from, to);
    assertTrue(leaderPairs > 0, "the synthetic epoch must actually elect some leader slots");
  }
}
