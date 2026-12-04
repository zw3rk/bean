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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * rc-2026w49 re-tag (cardano-ledger {@code 7e72138b4}, #6310): Dijkstra's EPOCH runs POOLUPDATE
 * after SNAP. POOLREAP adopts the staged parameters of the retiring pools only; every other pool
 * adopts its staged parameters, VRF key and voting key after the mark is frozen, so the new values
 * reach the NEXT mark, and the voting key is stamped {@code succ e} instead of {@code e}.
 *
 * <p>The discriminating observable is the mark snapshot a boundary freezes: before the re-tag it
 * carried the pool's NEW parameters at the boundary that activated them, from W49 it carries the
 * OLD ones. {@link LeiosPrototype#W42} keeps the previous order (control).
 */
final class W49PoolUpdateAfterSnapTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] POOL = filled(28, 0xC2);
  private static final String POOL_HEX = HEX.formatHex(POOL);
  private static final byte[] VRF_A = filled(32, 0x11);
  private static final byte[] VRF_B = filled(32, 0x12);
  private static final long EPOCH = 300L;
  private static final long OLD_COST = 340L;
  private static final long NEW_COST = 999L;

  /** (+) W49: the boundary that activates a staged row freezes the OLD vrf into its mark. */
  @Test
  void w49MarkFrozenAtTheActivatingBoundaryHoldsTheOldVrf() {
    LedgerState s = armed(LeiosPrototype.W49);
    registerThenReRegisterAndCross(s);
    // the live pool already runs the new parameters (POOLUPDATE ran at the end of the tick) ...
    assertArrayEquals(VRF_B, s.poolVrfKeyHash(POOL_HEX).orElseThrow());
    assertEquals(NEW_COST, s.currentPoolParametersOf(POOL_HEX).orElseThrow().cost());
    // ... but the mark SNAP froze at this boundary still holds the old ones.
    assertArrayEquals(VRF_A, markVrf(s));
    assertTrue(s.futureStakePools().isEmpty(), "POOLUPDATE leaves nothing staged");
  }

  /** (+) W49: the new vrf and parameters enter the NEXT mark, then the set one boundary later. */
  @Test
  void w49NewParametersReachTheNextMarkAndThenTheSet() {
    LedgerState s = armed(LeiosPrototype.W49);
    registerThenReRegisterAndCross(s);
    // `set` after the activating boundary is the previous mark: old parameters.
    assertEquals(OLD_COST, setCost(s));
    s.tickEpoch();
    assertArrayEquals(VRF_B, markVrf(s), "the next boundary's mark carries the new vrf");
    assertEquals(OLD_COST, setCost(s), "the set is still the mark of the activating boundary");
    s.tickEpoch();
    assertEquals(NEW_COST, setCost(s), "the new parameters govern one epoch later than before");
  }

  /**
   * (-) control, W42 keeps the previous order: POOLREAP before SNAP, new vrf in the mark at once.
   */
  @Test
  void w42MarkFrozenAtTheActivatingBoundaryHoldsTheNewVrf() {
    LedgerState s = armed(LeiosPrototype.W42);
    registerThenReRegisterAndCross(s);
    assertArrayEquals(VRF_B, s.poolVrfKeyHash(POOL_HEX).orElseThrow());
    assertArrayEquals(VRF_B, markVrf(s));
    s.tickEpoch();
    assertEquals(NEW_COST, setCost(s));
  }

  /** (+) W49 stamps a rotated voting key {@code succ e}; (-) W42 stamps {@code e}. */
  @Test
  void aRotatedVotingKeyIsStampedOneEpochLaterUnderW49() {
    LedgerState w49 = armed(LeiosPrototype.W49);
    registerThenReRegisterAndCross(w49);
    assertEquals(303L, w49.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
    assertEquals(Optional.of(303L), w49.leiosKeyStampFor(POOL_HEX, 304L));

    LedgerState w42 = armed(LeiosPrototype.W42);
    registerThenReRegisterAndCross(w42);
    assertEquals(302L, w42.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
  }

  /** (+) a retiring pool still adopts its staged row in POOLREAP and leaves no row behind. */
  @Test
  void aRetiringPoolIsReapedAndNothingStaysStagedForIt() {
    LedgerState s = armed(LeiosPrototype.W49);
    register(s, POOL, VRF_A, params(0x01, OLD_COST));
    s.tickEpoch();
    register(s, POOL, VRF_B, params(0x02, NEW_COST));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRetirement(POOL, EPOCH + 2))));
    assertEquals(1, s.futureStakePools().size());
    s.tickEpoch(); // enters 302 = the retirement epoch
    assertTrue(s.poolVrfKeyHash(POOL_HEX).isEmpty(), "the pool retired at 302");
    assertFalse(s.futureStakePools().containsKey(POOL_HEX));
    assertTrue(s.currentPoolParametersOf(POOL_HEX).isEmpty());
  }

  /** (+) a rollback across the boundary restores the staged row, the live pool and the stamp. */
  @Test
  void rollingBackTheActivatingBoundaryRestoresTheStagedRow() {
    LedgerState s = armed(LeiosPrototype.W49);
    s.enableJournal(8);
    s.beginBlock(new LedgerPoint(1, filled(32, 0x01)));
    register(s, POOL, VRF_A, params(0x01, OLD_COST));
    s.commitBlock();
    s.tickEpoch();
    s.beginBlock(new LedgerPoint(2, filled(32, 0x02)));
    register(s, POOL, VRF_B, params(0x02, NEW_COST));
    s.commitBlock();
    s.beginBlock(new LedgerPoint(3, filled(32, 0x03)));
    s.tickEpoch();
    assertArrayEquals(VRF_B, s.poolVrfKeyHash(POOL_HEX).orElseThrow());
    s.rollbackTo(new LedgerPoint(2, filled(32, 0x02)));
    assertArrayEquals(VRF_A, s.poolVrfKeyHash(POOL_HEX).orElseThrow());
    assertEquals(OLD_COST, s.currentPoolParametersOf(POOL_HEX).orElseThrow().cost());
    assertEquals(1, s.futureStakePools().size(), "the staged re-registration is back");
    assertEquals(301L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn() + 1L);
  }

  /**
   * (+) A Conway-rule boundary of a W49 network (magic-164 is Conway for its first epochs) has no
   * POOLUPDATE: Conway's POOLREAP activates every staged row, exactly as under W42.
   */
  @Test
  void aConwayRuleBoundaryOfAW49NetworkActivatesEveryStagedRow() {
    for (LeiosPrototype generation : List.of(LeiosPrototype.W49, LeiosPrototype.W42)) {
      LedgerState s = armed(generation);
      register(s, POOL, VRF_A, params(0x01, OLD_COST));
      s.tickEpoch(null, Map.of(), List.of(), false);
      register(s, POOL, VRF_B, params(0x02, NEW_COST));
      assertEquals(1, s.futureStakePools().size());
      s.tickEpoch(null, Map.of(), List.of(), false);
      assertTrue(s.futureStakePools().isEmpty(), generation + ": nothing stays staged");
      assertEquals(NEW_COST, s.currentPoolParametersOf(POOL_HEX).orElseThrow().cost());
      assertArrayEquals(VRF_B, s.poolVrfKeyHash(POOL_HEX).orElseThrow());
      // Conway order: SNAP before POOLREAP, so the mark still holds the old vrf, for both.
      assertArrayEquals(VRF_A, markVrf(s));
      // stamped with the entered epoch (POOLREAP's e), not succ e
      assertEquals(302L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
    }
  }

  /** (+) A W49 network's Dijkstra boundary after Conway ones still splits POOLREAP/POOLUPDATE. */
  @Test
  void theFirstDijkstraBoundaryAfterConwayOnesStillRunsPoolUpdate() {
    LedgerState s = armed(LeiosPrototype.W49);
    register(s, POOL, VRF_A, params(0x01, OLD_COST));
    s.tickEpoch(null, Map.of(), List.of(), false);
    register(s, POOL, VRF_B, params(0x02, NEW_COST));
    s.tickEpoch(null, Map.of(), List.of(), true);
    assertArrayEquals(VRF_A, markVrf(s));
    assertArrayEquals(VRF_B, s.poolVrfKeyHash(POOL_HEX).orElseThrow());
    assertEquals(303L, s.w42BlsStamp(POOL_HEX).orElseThrow().registeredIn());
  }

  /** (+) A pool that re-registers then retires is refunded to the NEW reward account (W49). */
  @Test
  void aReRegisteredThenRetiredPoolRefundsToTheNewRewardAccount() {
    LedgerState s = armed(LeiosPrototype.W49);
    Credential oldReward = Credential.keyHash(filled(28, 0x95));
    Credential newReward = Credential.keyHash(filled(28, 0x96));
    s.seedPots(new Pots(0L, 0L, 0L));
    s.seedPoolDeposit(500L);
    for (Credential c : List.of(oldReward, newReward)) {
      s.applyStakeCerts(new TxStakeCerts(List.of(), List.of(c), List.of(), List.of(), List.of()));
    }
    register(s, POOL, VRF_A, params(0x01, OLD_COST));
    s.tickEpoch();
    PoolParameters moved =
        new PoolParameters(1_000L, NEW_COST, Ratio.of(1, 50), newReward, List.of())
            .withLeiosKey(params(0x02, NEW_COST).rawLeiosKey());
    register(s, POOL, VRF_B, moved);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRetirement(POOL, EPOCH + 2))));
    s.tickEpoch();
    assertTrue(s.poolVrfKeyHash(POOL_HEX).isEmpty());
    assertEquals(500L, s.rewardBalanceOf(newReward), "refund follows the staged reward account");
    assertEquals(0L, s.rewardBalanceOf(oldReward));
  }

  /** Register (A, key1, old cost) at 300, enter 301, re-register (B, key2, new cost), enter 302. */
  private static void registerThenReRegisterAndCross(LedgerState s) {
    register(s, POOL, VRF_A, params(0x01, OLD_COST));
    s.tickEpoch();
    register(s, POOL, VRF_B, params(0x02, NEW_COST));
    s.tickEpoch();
  }

  private static byte[] markVrf(LedgerState s) {
    PoolDistribution d = s.leiosCommitteeDistributionForEpoch(s.currentEpoch() + 1).orElseThrow();
    return d.poolForId(POOL_HEX).vrfKeyHash();
  }

  private static long setCost(LedgerState s) {
    return s.setSnapshotPoolParametersOf(POOL_HEX).params().orElseThrow().cost();
  }

  private static LedgerState armed(LeiosPrototype prototype) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(prototype);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of(), Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, EPOCH);
    return s;
  }

  private static void register(LedgerState s, byte[] pool, byte[] vrf, PoolParameters params) {
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRegistration(pool, vrf, params)),
            List.of()));
  }

  private static PoolParameters params(int key, long cost) {
    return new PoolParameters(
            1_000L, cost, Ratio.of(1, 50), Credential.keyHash(filled(28, 0x95)), List.of())
        .withLeiosKey(Optional.of(PoolParameters.encodeLeiosKey(filled(96, key), filled(48, key))));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
