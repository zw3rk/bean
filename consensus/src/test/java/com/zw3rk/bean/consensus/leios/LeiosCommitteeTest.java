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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LeiosCommittee} — σ_c coverage selection + the quorum check, with the testnet
 * respin {@code voter_id} order (stake ASCENDING, ties in ascending pool-id byte order, duplicates
 * dropped keeping the first — the upstream {@code mkCommitteeEveryoneVotes}). Pure,
 * freeze-independent; covers the happy path, deterministic ordering, and adversarial inputs.
 */
final class LeiosCommitteeTest {

  /** A 4-byte big-endian pool id, so {@code compareUnsigned} ordering is well-defined. */
  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static PoolStake pool(int id, long stake) {
    return new PoolStake(pid(id), stake);
  }

  @Test
  void truncatesToCoverageTarget() {
    // Stakes 100,80,60,40,20 (total 300); σ_c = 0.6 → threshold 180: the LARGEST pools are taken
    // until cumulative 100, then 180 ≥ 180 — the committee SET is {100, 80}. voter_ids are then
    // assigned in the respin ASCENDING-stake order: 80 → 0, 100 → 1.
    LeiosCommittee c =
        LeiosCommittee.select(
            List.of(pool(1, 100), pool(2, 80), pool(3, 60), pool(4, 40), pool(5, 20)), 60, 100);
    assertEquals(2, c.size());
    assertEquals(300, c.totalActiveStake());
    assertEquals(180, c.committeeStake());
    assertEquals(0, c.voterId(pid(2)).orElseThrow(), "smaller stake (80) sorts first");
    assertEquals(1, c.voterId(pid(1)).orElseThrow(), "larger stake (100) sorts last");
    assertTrue(c.voterId(pid(3)).isEmpty());
  }

  @Test
  void fullCoverageTakesEveryStakedPool() {
    // σ_c = 1/1 is the live respin setting — the "everyone votes" committee over nesPd.
    LeiosCommittee c = LeiosCommittee.select(List.of(pool(1, 10), pool(2, 5), pool(3, 1)), 1, 1);
    assertEquals(3, c.size());
    assertEquals(16, c.committeeStake());
    // Ascending-stake order: 1 → 0, 5 → 1, 10 → 2.
    assertEquals(0, c.voterId(pid(3)).orElseThrow());
    assertEquals(1, c.voterId(pid(2)).orElseThrow());
    assertEquals(2, c.voterId(pid(1)).orElseThrow());
  }

  @Test
  void voterIdsAscendByStakeWeight() {
    // The respin order (mkCommitteeEveryoneVotes sortOn voterWeight): ascending stake — voter 0 is
    // the SMALLEST-stake member; normalized weight orders exactly as raw stake.
    LeiosCommittee c =
        LeiosCommittee.select(List.of(pool(7, 400), pool(3, 25), pool(9, 100), pool(1, 50)), 1, 1);
    assertEquals(0, c.voterId(pid(3)).orElseThrow(), "stake 25 → seat 0");
    assertEquals(1, c.voterId(pid(1)).orElseThrow(), "stake 50 → seat 1");
    assertEquals(2, c.voterId(pid(9)).orElseThrow(), "stake 100 → seat 2");
    assertEquals(3, c.voterId(pid(7)).orElseThrow(), "stake 400 → seat 3");
    assertEquals(25, c.member(0).orElseThrow().stake());
    assertEquals(400, c.member(3).orElseThrow().stake());
  }

  @Test
  void ordersByStakeAscendingTieBrokenByAscendingPoolId() {
    // Equal stakes: ascending pool-id byte order breaks the tie (the upstream stable sortOn over
    // the Map.toList pool-id-ascending input), so pid(1) gets voter_id 0, pid(2) gets 1 — however
    // the input was ordered.
    LeiosCommittee c = LeiosCommittee.select(List.of(pool(2, 50), pool(1, 50)), 1, 1);
    assertEquals(0, c.voterId(pid(1)).orElseThrow());
    assertEquals(1, c.voterId(pid(2)).orElseThrow());
    assertEquals(50, c.member(0).orElseThrow().stake());
    // And a tie in the middle of unequal stakes keeps ascending id order between the tied pair.
    LeiosCommittee c2 =
        LeiosCommittee.select(List.of(pool(5, 60), pool(4, 30), pool(2, 30), pool(3, 10)), 1, 1);
    assertEquals(0, c2.voterId(pid(3)).orElseThrow(), "10 → seat 0");
    assertEquals(1, c2.voterId(pid(2)).orElseThrow(), "30-tie: lower id first");
    assertEquals(2, c2.voterId(pid(4)).orElseThrow(), "30-tie: higher id second");
    assertEquals(3, c2.voterId(pid(5)).orElseThrow(), "60 → seat 3");
  }

  @Test
  void zeroStakePoolsAreSeatedUnderEveryoneVotesButNotUnderTruncation() {
    // WP12: under σ_c = 1/1 (everyone votes) EVERY nesPd entry is seated — nesPd DOES carry
    // zero-stake entries (calculatePoolDistr' seats any snapshot pool with numDelegators > 0;
    // the live testnet committee's seat 0 has active_stake = 0). Weight 0 sorts first.
    LeiosCommittee c = LeiosCommittee.select(List.of(pool(1, 100), pool(2, 0)), 1, 1);
    assertEquals(2, c.size());
    assertEquals(0, c.voterId(pid(2)).orElseThrow(), "the zero-stake pool takes the lowest seat");
    assertEquals(1, c.voterId(pid(1)).orElseThrow());
    // Under a real truncation (σ_c < 1) a zero-stake pool contributes no coverage and is not
    // seated (no upstream counterpart exists for this mode yet).
    LeiosCommittee t = LeiosCommittee.select(List.of(pool(1, 100), pool(2, 0)), 1, 2);
    assertTrue(t.voterId(pid(2)).isEmpty());
  }

  @Test
  void quorumMetAndNotMet() {
    // total 300; committee = top 4 by coverage (σ_c 0.9 → threshold 270; cumulative
    // 100,180,240,280) = stakes {40,60,80,100} — seated ASCENDING: 40→0, 60→1, 80→2, 100→3.
    LeiosCommittee c =
        LeiosCommittee.select(
            List.of(pool(1, 100), pool(2, 80), pool(3, 60), pool(4, 40), pool(5, 20)), 90, 100);
    assertEquals(4, c.size());
    assertTrue(c.allMembers(List.of(1, 2, 3)));
    // signers {1,2,3} = 60+80+100 = 240 ≥ 0.75·300 = 225 → quorum; {2,3} = 180 < 225 → no quorum.
    assertEquals(240, c.signedStake(List.of(1, 2, 3)));
    assertTrue(c.reachesQuorum(List.of(1, 2, 3), 3, 4));
    assertFalse(c.reachesQuorum(List.of(2, 3), 3, 4));
  }

  @Test
  void signedStakeRejectsNonMember() {
    LeiosCommittee c = LeiosCommittee.select(List.of(pool(1, 100), pool(2, 80)), 1, 1);
    assertFalse(c.allMembers(List.of(0, 5)));
    assertThrows(IllegalArgumentException.class, () -> c.signedStake(List.of(0, 5)));
  }

  @Test
  void duplicatePoolIdsDroppedKeepingTheFirst() {
    // A duplicate pool id derives a duplicate voting vkey (the vote key is a pure function of the
    // pool id): the upstream nubBy drops it keeping the FIRST occurrence — never a hard error.
    LeiosCommittee c = LeiosCommittee.select(List.of(pool(2, 30), pool(1, 100), pool(1, 50)), 1, 1);
    assertEquals(2, c.size(), "the duplicate entry is dropped");
    assertEquals(100, c.member(c.voterId(pid(1)).orElseThrow()).orElseThrow().stake());
    assertEquals(130, c.totalActiveStake(), "the dropped duplicate's stake is not counted");
  }

  @Test
  void invalidCoverageRejected() {
    List<PoolStake> dist = List.of(pool(1, 100));
    assertThrows(IllegalArgumentException.class, () -> LeiosCommittee.select(dist, 0, 100));
    assertThrows(IllegalArgumentException.class, () -> LeiosCommittee.select(dist, 101, 100));
    assertThrows(IllegalArgumentException.class, () -> LeiosCommittee.select(dist, 1, 0));
  }

  @Test
  void emptyDistributionYieldsEmptyCommittee() {
    LeiosCommittee c = LeiosCommittee.select(List.of(), 3, 4);
    assertEquals(0, c.size());
    assertEquals(0, c.totalActiveStake());
    assertTrue(c.member(0).isEmpty());
  }

  /**
   * The upstream seat-ordering defect (leios voting): upstream {@code getLeiosCommittee} sorts on
   * {@code individualPoolStake} — the pool's RELATIVE stake σ — while bean sorted on the absolute
   * lovelace total. Those rank differently, so bean's committee disagreed with the network's and
   * every received vote had to be brute-force recovered (3,619 recoveries observed live). Order
   * MUST follow σ, not the absolute total.
   */
  @Test
  void ordersByRelativeStakeNotAbsoluteTotal() {
    // A: bigger absolute total (1000) but SMALLER σ (1/10). B: smaller total (900), BIGGER σ
    // (2/10).
    // Ascending σ ⇒ A first. Sorting on the absolute total would put B first.
    PoolStake a = new PoolStake(pid(1), 1000, 1, 10);
    PoolStake b = new PoolStake(pid(2), 900, 2, 10);
    LeiosCommittee c = LeiosCommittee.select(List.of(a, b), 1, 1);
    assertEquals(0, c.voterId(pid(1)).orElseThrow(), "smaller σ (1/10) takes the lower voter_id");
    assertEquals(1, c.voterId(pid(2)).orElseThrow(), "larger σ (2/10) takes the higher voter_id");
  }

  /**
   * The live shape: bean's 8 testnet pools all carried an identical absolute total
   * (1_000_000_000_000) — an 8-way tie under the old rule — while their σ differed, so the network
   * ordered them strictly. σ ordering must break what the absolute total ties.
   */
  @Test
  void distinguishesPoolsThatTieOnAbsoluteTotal() {
    long tied = 1_000_000_000_000L;
    // Distinct σ with DIFFERENT denominators — an exact-rational comparison is required; comparing
    // numerators alone, or via double, must not decide this.
    PoolStake a = new PoolStake(pid(0x0505), tied, 3, 7); // 0.428571…
    PoolStake b = new PoolStake(pid(0x49ce), tied, 2, 5); // 0.4
    PoolStake c0 = new PoolStake(pid(0x8323), tied, 5, 11); // 0.454545…
    LeiosCommittee c = LeiosCommittee.select(List.of(a, b, c0), 1, 1);
    assertEquals(0, c.voterId(pid(0x49ce)).orElseThrow(), "σ=2/5 smallest");
    assertEquals(1, c.voterId(pid(0x0505)).orElseThrow(), "σ=3/7 middle");
    assertEquals(2, c.voterId(pid(0x8323)).orElseThrow(), "σ=5/11 largest");
  }

  /** Equal σ still falls back to ascending pool id — the upstream stable-sort tie-break. */
  @Test
  void equalRelativeStakeStillTieBreaksOnPoolId() {
    LeiosCommittee c =
        LeiosCommittee.select(
            List.of(
                new PoolStake(pid(9), 500, 1, 4),
                new PoolStake(pid(2), 700, 1, 4),
                new PoolStake(pid(5), 100, 1, 4)),
            1,
            1);
    assertEquals(0, c.voterId(pid(2)).orElseThrow());
    assertEquals(1, c.voterId(pid(5)).orElseThrow());
    assertEquals(2, c.voterId(pid(9)).orElseThrow());
  }

  /** No σ supplied ⇒ the legacy (stake, 1) rational, so absolute-stake ordering is preserved. */
  @Test
  void legacyTwoArgConstructorOrdersByAbsoluteStake() {
    LeiosCommittee c = LeiosCommittee.select(List.of(pool(1, 100), pool(2, 80)), 1, 1);
    assertEquals(0, c.voterId(pid(2)).orElseThrow());
    assertEquals(1, c.voterId(pid(1)).orElseThrow());
  }
}
