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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The committee CUTOFF changes generation to generation, and a different membership means different
 * SEAT INDICES — a vote carries only a {@code word16} index, so a node that seats a different set
 * resolves every incoming vote to the wrong key and can neither verify a certificate nor contribute
 * to one.
 *
 * <ul>
 *   <li><b>{@code prototype-2026w35}</b> — take pools in descending stake while the stake
 *       accumulated by the PRECEDING seats is below 99 % ({@code selectCommitteeByStake} with a
 *       coverage target).
 *   <li><b>{@code prototype-2026w36}</b> — take {@code min(leiosCommitteeSize, n)} pools by COUNT,
 *       ordered {@code (Down stake, poolId)}. Upstream is {@code seatedLeiosCandidates}
 *       (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/State/LeiosCommittee.hs}), reached from
 *       consensus's {@code getLeiosCommittee}, which now takes the committee straight off the
 *       ledger's stake snapshot (ouroboros-consensus {@code
 *       5ed44e5f25b3abb42425d0a6e44947d9fb6f6295}, {@code
 *       ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Ledger.hs:1026-1047}).
 * </ul>
 *
 * <p>No wire signal distinguishes the two rules, so the generation decides.
 */
final class Regression_w36_committee_top_n_by_count {

  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static LeiosBlsStake pool(int id, long sigmaNum, long sigmaDen) {
    return LeiosBlsStake.keyless(pid(id), sigmaNum, sigmaNum, sigmaDen);
  }

  private static List<Integer> seatedPoolIds(LeiosSeatCommittee committee) {
    List<Integer> ids = new ArrayList<>();
    for (LeiosSeatCommittee.Seat s : committee.seats()) {
      byte[] p = s.poolId();
      ids.add(((p[0] & 0xFF) << 24) | ((p[1] & 0xFF) << 16) | ((p[2] & 0xFF) << 8) | (p[3] & 0xFF));
    }
    return ids;
  }

  /** Ten pools of descending stake, offered in a deliberately scrambled order. */
  private static List<LeiosBlsStake> tenPools() {
    List<LeiosBlsStake> d = new ArrayList<>();
    for (int i : new int[] {7, 2, 9, 4, 1, 6, 3, 10, 5, 8}) {
      d.add(pool(i, 11 - i, 55)); // pool 1 has the most stake, pool 10 the least; Σσ = 1
    }
    return d;
  }

  @Test
  void w36SeatsTheTopNPoolsByCount() {
    LeiosSeatCommittee committee = LeiosSeatCommittee.selectTopByCount(tenPools(), 3);
    assertEquals(List.of(1, 2, 3), seatedPoolIds(committee), "the three largest, largest first");
  }

  @Test
  void w36TakesEveryPoolWhenTheSizeExceedsTheDistribution() {
    LeiosSeatCommittee committee = LeiosSeatCommittee.selectTopByCount(tenPools(), 1000);
    assertEquals(
        List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10),
        seatedPoolIds(committee),
        "min(committeeSize, n) — upstream's `size = min (fromIntegral committeeSize) (V.length "
            + "candidates)`");
  }

  /**
   * {@code selectLeiosCommittee _ _ 0 _ = emptyLeiosCommittee} — a size of zero is legal and yields
   * no seats at all, which is very different from "unbounded".
   */
  @Test
  void w36SeatsNobodyWhenTheCommitteeSizeIsZero() {
    assertEquals(0, LeiosSeatCommittee.selectTopByCount(tenPools(), 0).size());
  }

  /**
   * Equal stake is broken by ASCENDING pool id — {@code compare (Down (lcStake a), lcPoolId a) …}.
   * With a count cutoff this decides MEMBERSHIP, not merely order, so it is far more load-bearing
   * than it was under the coverage rule.
   */
  @Test
  void w36BreaksEqualStakeByAscendingPoolId() {
    List<LeiosBlsStake> tied =
        List.of(pool(9, 1, 4), pool(3, 1, 4), pool(7, 1, 4), pool(5, 1, 4));
    assertEquals(List.of(3, 5), seatedPoolIds(LeiosSeatCommittee.selectTopByCount(tied, 2)));
  }

  @Test
  void w36RefusesANegativeCommitteeSize() {
    assertThrows(
        IllegalArgumentException.class, () -> LeiosSeatCommittee.selectTopByCount(tenPools(), -1));
  }

  /**
   * The two rules genuinely disagree on this distribution — if they ever stop disagreeing the whole
   * dual-mode committee gate is vacuous. Ten pools of descending stake cover 99 % only after the
   * ninth seat, so w35 seats nine where w36's size of 3 seats three.
   */
  @Test
  void theTwoCutoffsDisagree() {
    List<Integer> w35 = seatedPoolIds(LeiosSeatCommittee.select(tenPools()));
    List<Integer> w36 = seatedPoolIds(LeiosSeatCommittee.selectTopByCount(tenPools(), 3));
    assertTrue(w35.size() > w36.size(), "w35 covers 99 % of stake: " + w35);
    assertEquals(List.of(1, 2, 3), w36);
  }

  // ---- the dispatcher the producer uses ----------------------------------------------------

  private static LeiosParams paramsWithCommitteeSize(long committeeSize) {
    return new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, committeeSize, 10);
  }

  @Test
  void theGenerationSelectsTheRule() {
    assertEquals(
        List.of(1, 2, 3),
        seatedPoolIds(
            LeiosSeatCommittee.select(
                tenPools(), paramsWithCommitteeSize(3), LeiosPrototype.W36)),
        "w36 uses leiosCommitteeSize");
    assertEquals(
        seatedPoolIds(LeiosSeatCommittee.select(tenPools())),
        seatedPoolIds(
            LeiosSeatCommittee.select(
                tenPools(), paramsWithCommitteeSize(3), LeiosPrototype.NONE)),
        "w35 ignores leiosCommitteeSize entirely and keeps the 99 % coverage rule");
  }
}
