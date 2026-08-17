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
package com.zw3rk.bean.consensus.leios.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.PoolStake;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: the Leios committee must be ordered by the pool's RELATIVE stake σ — the ledger's
 * {@code individualPoolStake} out of {@code nesPd} — not by its absolute lovelace total.
 *
 * <p>Upstream {@code getLeiosCommittee} (Dijkstra, {@code Shelley/Ledger/Ledger.hs:1009}) feeds
 * {@code mkCommitteeEveryoneVotes} with {@code individualPoolStake ips} and sorts on it ({@code
 * sortOn voterWeight}, {@code LeiosDemoTypes.hs:680}). bean sorted on {@code totalStake} instead.
 * Where σ carries a per-pool denominator (the {@code SnapshotLoader} path reads an exact
 * numerator/denominator straight from the ledger CBOR) the two rank pools differently, so bean's
 * seat table can diverge from the network's.
 *
 * <p>SCOPE: this pins the ORDERING RULE against upstream and nothing more. On the live networks it
 * is currently a no-op — the from-genesis {@code StakeSnapshots.distributionOf} path derives σ with
 * a denominator common to every pool, so σ ordering collapses onto absolute ordering there, which
 * {@link #commonDenominatorOrdersIdenticallyToAbsoluteStake} pins. Making bean's committee actually
 * match the network's additionally requires bean's per-pool stake to equal {@code nesPd}'s, which is
 * tracked separately.
 *
 * <p>Do not read this test as a fix for any observed vote-attribution symptom: the seat-ordering
 * explanation for those was investigated and refuted, and the docs asserting it were dropped rather
 * than merged. The rule is worth pinning on its own terms.
 */
final class Regression_leios_committee_sigma_ordering {

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  @Test
  void sigmaWithPerPoolDenominatorsOutranksTheAbsoluteTotal() {
    // Absolute totals ascend 1..3; σ descends. Ordering MUST follow σ.
    PoolStake big = new PoolStake(pid(1), 3_000_000L, 1, 100); // σ = 0.01, largest total
    PoolStake mid = new PoolStake(pid(2), 2_000_000L, 1, 50); // σ = 0.02
    PoolStake small = new PoolStake(pid(3), 1_000_000L, 1, 25); // σ = 0.04, smallest total
    LeiosCommittee c = LeiosCommittee.select(List.of(big, mid, small), 1, 1);
    assertEquals(0, c.voterId(pid(1)).orElseThrow(), "σ=1/100 first despite the largest total");
    assertEquals(1, c.voterId(pid(2)).orElseThrow());
    assertEquals(2, c.voterId(pid(3)).orElseThrow(), "σ=1/25 last despite the smallest total");
  }

  /**
   * σ comparison must be exact. At testnet magnitudes a {@code double} mantissa collapses distinct
   * σ values, which would silently reintroduce the ties this ordering exists to break.
   */
  @Test
  void sigmaComparisonIsExactAtLedgerMagnitudes() {
    long den = 45_000_000_000_000_000L; // total active stake, lovelace
    PoolStake a = new PoolStake(pid(0x0505), 1_000_000_000_000L, 1_000_000_000_001L, den);
    PoolStake b = new PoolStake(pid(0x49ce), 1_000_000_000_000L, 1_000_000_000_000L, den);
    LeiosCommittee c = LeiosCommittee.select(List.of(a, b), 1, 1);
    assertEquals(0, c.voterId(pid(0x49ce)).orElseThrow(), "one lovelace less sorts first");
    assertEquals(1, c.voterId(pid(0x0505)).orElseThrow());
  }

  /**
   * The from-genesis shape: a denominator common to every pool means σ ordering collapses onto
   * absolute-stake ordering, so this fix cannot change that path's seats. Pinned so the limitation
   * is explicit rather than assumed.
   */
  @Test
  void commonDenominatorOrdersIdenticallyToAbsoluteStake() {
    long total = 3_000_000L;
    LeiosCommittee c =
        LeiosCommittee.select(
            List.of(
                new PoolStake(pid(1), 1_500_000L, 1_500_000L, total),
                new PoolStake(pid(2), 1_000_000L, 1_000_000L, total),
                new PoolStake(pid(3), 500_000L, 500_000L, total)),
            1,
            1);
    assertEquals(0, c.voterId(pid(3)).orElseThrow());
    assertEquals(1, c.voterId(pid(2)).orElseThrow());
    assertEquals(2, c.voterId(pid(1)).orElseThrow());
  }
}
