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
package com.zw3rk.bean.network.protocols.peerselection;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.LedgerPeersKind;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import java.util.List;
import java.util.random.RandomGenerator;
import org.junit.jupiter.api.Test;

/** Tests for the stake-weighted ledger-peer sampling core ({@link LedgerPeers}). */
final class LedgerPeersTest {

  private static RelayAccessPoint relay(String name) {
    return new RelayAccessPoint.Domain(name, 3001);
  }

  private static PoolRelays pool(long stakeNum, long stakeDen, String relayName) {
    return new PoolRelays(Rational.of(stakeNum, stakeDen), List.of(relay(relayName)));
  }

  private static RandomGenerator rng() {
    return new java.util.Random(0xBEAFL);
  }

  @Test
  void poolRelaysAreCappedPerPool() {
    // PS-6: a pool registering more relays than the cap is truncated; a normal pool is untouched.
    java.util.List<RelayAccessPoint> many = new java.util.ArrayList<>();
    for (int i = 0; i < LedgerPeers.MAX_RELAYS_PER_POOL + 8; i++) {
      many.add(relay("relay" + i + ".example"));
    }
    assertEquals(
        LedgerPeers.MAX_RELAYS_PER_POOL, new PoolRelays(Rational.of(1, 1), many).relays().size());
    assertEquals(1, pool(1, 1, "one.example").relays().size());
  }

  // ---- recomputeRelativeStake -------------------------------------------------------------

  @Test
  void bigRecomputeRenormalizesLinearly() {
    // raw stakes 1,1,2 (sum 4) → normalized 1/4, 1/4, 1/2 (identity weighting).
    List<PoolRelays> out =
        LedgerPeers.recomputeRelativeStake(
            LedgerPeersKind.BIG, List.of(pool(1, 1, "a"), pool(1, 1, "b"), pool(2, 1, "c")));
    assertEquals(Rational.of(1, 4), out.get(0).stake());
    assertEquals(Rational.of(1, 4), out.get(1).stake());
    assertEquals(Rational.of(1, 2), out.get(2).stake());
  }

  @Test
  void allRecomputeAppliesSqrtWeighting() {
    // raw 1,4 → sqrt 1,2 → normalized 1/3, 2/3 (small pool flattened up).
    List<PoolRelays> out =
        LedgerPeers.recomputeRelativeStake(
            LedgerPeersKind.ALL, List.of(pool(1, 1, "a"), pool(4, 1, "b")));
    assertEquals(Rational.of(1, 3), out.get(0).stake());
    assertEquals(Rational.of(2, 3), out.get(1).stake());
  }

  @Test
  void recomputeDropsRelaylessPools() {
    PoolRelays empty = new PoolRelays(Rational.of(1, 1), List.of());
    List<PoolRelays> out =
        LedgerPeers.recomputeRelativeStake(LedgerPeersKind.BIG, List.of(pool(1, 1, "a"), empty));
    assertEquals(1, out.size());
    assertEquals(Rational.ONE, out.get(0).stake()); // sole survivor renormalizes to 1
  }

  // ---- big-ledger truncation --------------------------------------------------------------

  @Test
  void bigLedgerExcludesPoolsBeyondTheNinetyPercentQuota() {
    // 0.6 / 0.35 / 0.05 → sorted desc, cumulative 0.6, 0.95, 1.0. The 0.05 pool's predecessor
    // cumulative (0.95) exceeds 0.9, so it is dropped → only 2 pools in the big map.
    List<PoolRelays> pools =
        List.of(pool(60, 100, "big"), pool(35, 100, "mid"), pool(5, 100, "small"));
    assertEquals(2, LedgerPeers.accumulatedBig(pools).size());

    // The excluded small pool's relay is never sampled as a big-ledger peer.
    List<RelayAccessPoint> sample = LedgerPeers.selectBig(rng(), pools, 1000);
    assertFalse(sample.contains(relay("small")), "small pool is outside the 90% big-ledger set");
    assertEquals(1000, sample.size());
  }

  @Test
  void bigLedgerKeepsTheQuotaCrossingPool() {
    // 0.5 / 0.5 → cumulative 0.5, 1.0. The second pool's predecessor cumulative (0.5) is ≤ 0.9, so
    // it is kept even though it crosses 0.9 — both pools are big-ledger peers.
    assertEquals(2, LedgerPeers.accumulatedBig(List.of(pool(1, 2, "a"), pool(1, 2, "b"))).size());
  }

  // ---- pickPeers --------------------------------------------------------------------------

  @Test
  void selectAllFromEmptyPoolsIsEmpty() {
    assertTrue(LedgerPeers.selectAll(rng(), List.of(), 5).isEmpty());
  }

  @Test
  void selectAllFromSinglePoolAlwaysReturnsItsRelay() {
    List<RelayAccessPoint> sample = LedgerPeers.selectAll(rng(), List.of(pool(1, 1, "only")), 5);
    assertEquals(5, sample.size());
    assertTrue(sample.stream().allMatch(r -> r.equals(relay("only"))));
  }

  @Test
  void selectAllIsStakeWeighted() {
    // 0.99 vs 0.01 → sqrt-weighted ≈ 0.909 / 0.091, so the heavy pool dominates but the light pool
    // is still sampled sometimes (weighted, not exclusive). Deterministic under the fixed seed.
    List<PoolRelays> pools = List.of(pool(99, 100, "heavy"), pool(1, 100, "light"));
    List<RelayAccessPoint> sample = LedgerPeers.selectAll(rng(), pools, 2000);
    long heavy = sample.stream().filter(r -> r.equals(relay("heavy"))).count();
    long light = sample.stream().filter(r -> r.equals(relay("light"))).count();
    assertEquals(2000, heavy + light);
    assertTrue(heavy > 1500, "heavy pool should win the majority; got " + heavy);
    assertTrue(light > 50, "light pool should still appear (weighted, not excluded); got " + light);
  }

  // ---- distinctRelays: the #110 stake-INDEPENDENT upstream-diversity primitive ----------------

  @Test
  void distinctRelaysEnumeratesAcrossPoolsStakeIndependently() {
    // Four pools, THREE of them σ=0 (the from-genesis Dijkstra under-credit): the stake-weighted
    // samplers would never draw the σ=0 pools, yet distinctRelays returns all four relays.
    List<PoolRelays> pools =
        List.of(pool(1, 1, "a"), pool(0, 1, "b"), pool(0, 1, "c"), pool(0, 1, "d"));
    List<RelayAccessPoint> out = LedgerPeers.distinctRelays(pools, 10);
    assertEquals(List.of(relay("a"), relay("b"), relay("c"), relay("d")), out);
  }

  @Test
  void distinctRelaysDeduplicatesEqualRelays() {
    // Two pools advertising the SAME relay collapse to one entry (dedup by value).
    List<PoolRelays> pools = List.of(pool(1, 1, "same"), pool(1, 1, "same"), pool(1, 1, "other"));
    assertEquals(List.of(relay("same"), relay("other")), LedgerPeers.distinctRelays(pools, 10));
  }

  @Test
  void distinctRelaysIsBoundedByTheLimit() {
    List<PoolRelays> pools = List.of(pool(1, 1, "a"), pool(1, 1, "b"), pool(1, 1, "c"));
    assertEquals(List.of(relay("a"), relay("b")), LedgerPeers.distinctRelays(pools, 2));
  }

  @Test
  void distinctRelaysIsDeterministic() {
    List<PoolRelays> pools = List.of(pool(3, 1, "x"), pool(7, 1, "y"), pool(2, 1, "z"));
    assertEquals(LedgerPeers.distinctRelays(pools, 5), LedgerPeers.distinctRelays(pools, 5));
  }

  @Test
  void distinctRelaysEmptyOrZeroLimitYieldsEmpty() {
    assertTrue(LedgerPeers.distinctRelays(List.of(), 5).isEmpty(), "no pools → empty");
    assertTrue(
        LedgerPeers.distinctRelays(List.of(pool(1, 1, "a")), 0).isEmpty(), "limit 0 → empty");
    assertTrue(
        LedgerPeers.distinctRelays(List.of(pool(1, 1, "a")), -3).isEmpty(),
        "negative limit → empty");
  }

  @Test
  void distinctRelaysSkipsRelaylessPools() {
    PoolRelays empty = new PoolRelays(Rational.of(1, 1), List.of());
    List<PoolRelays> pools = List.of(empty, pool(1, 1, "a"), empty, pool(1, 1, "b"));
    assertEquals(List.of(relay("a"), relay("b")), LedgerPeers.distinctRelays(pools, 10));
  }
}
