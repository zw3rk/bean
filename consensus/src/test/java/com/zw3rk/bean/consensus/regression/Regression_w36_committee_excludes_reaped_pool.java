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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeLoader;
import com.zw3rk.bean.consensus.leios.LeiosSeatCommittee;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRetirement;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * Finding 1, test 10 — the committee consequence, which is the one that bites magic-164 hardest.
 *
 * <p>A Leios vote carries only a {@code word16} SEAT INDEX. The roster those indices name is
 * derived from the epoch's {@code nesPd}, which is the aggregation of a frozen mark ({@code
 * StakeSnapshots.distributionOf}) — and a mark carries its OWN frozen pool set, so whether a pool
 * retiring at a boundary keeps a seat for the epoch that mark governs is decided by exactly the
 * ordering this change fixes.
 *
 * <p>Drop one member and every seat below it shifts by one. bean then resolves incoming votes to
 * the wrong keys: they verify against nothing, contribute to no certificate, and the symptom is a
 * turnout dip — indistinguishable, from the outside, from a diffusion problem.
 *
 * <p>Here MID is the rank-1 pool and retires into epoch 301. Under w36 POOLREAP precedes SNAP, so
 * the mark governing epoch 302 has no MID: SMALL is promoted from unseated into seat 1. Under w35
 * the same mark still seats MID at index 1 and SMALL not at all.
 */
final class Regression_w36_committee_excludes_reaped_pool {

  private static final long SEED_EPOCH = 300L;
  private static final long COMMITTEE_SIZE = 2L; // leiosCommitteeSize — the w36 top-N cutoff

  private static final byte[] BIG = filled(28, 0xB1);
  private static final byte[] MID = filled(28, 0xB2); // retires entering 301
  private static final byte[] SMALL = filled(28, 0xB3);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static PoolParameters pp(int rewardAcctByte) {
    return new PoolParameters(
        1_000L, 340L, Ratio.of(1, 50), key(rewardAcctByte), List.of(key(0x77)));
  }

  /** BIG 1000, MID 600 (retiring into 301), SMALL 400; no pool deposit, so ranks stay clean. */
  private static LedgerState scenario(LeiosPrototype prototype) {
    LedgerState s = new LedgerState();
    s.setLeiosPrototype(prototype);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0xD1), key(0xD2), key(0xD3)),
            List.of(),
            List.of(
                new PoolRegistration(BIG, filled(32, 0x1A), pp(0x91)),
                new PoolRegistration(MID, filled(32, 0x1B), pp(0x92)),
                new PoolRegistration(SMALL, filled(32, 0x1C), pp(0x93))),
            List.of()));
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(
                new PoolDelegation(key(0xD1), BIG),
                new PoolDelegation(key(0xD2), MID),
                new PoolDelegation(key(0xD3), SMALL)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
    s.applyTransaction(produce(0x31, 0xD1, 1_000L));
    s.applyTransaction(produce(0x32, 0xD2, 600L));
    s.applyTransaction(produce(0x33, 0xD3, 400L));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    s.seedSnapshots(empty, empty, empty, SEED_EPOCH);
    s.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new PoolRetirement(MID, SEED_EPOCH + 1))));
    return s;
  }

  /** The seated roster, in seat-index order, as pool-id hex. */
  private static List<String> seatedPoolIds(LedgerState s) {
    PoolDistribution pd = s.poolDistributionForEpoch(SEED_EPOCH + 2).orElseThrow();
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.selectTopByCount(
            LeiosBlsStakeLoader.join(pd, s::currentPoolParametersOf).entries(), COMMITTEE_SIZE);
    return committee.seats().stream()
        .map(seat -> HexFormat.of().formatHex(seat.poolId()))
        .collect(Collectors.toList());
  }

  @Test
  void aW36CommitteeSeatsTheNextPoolWhenTheRankOnePoolIsReaped() {
    LedgerState s = scenario(LeiosPrototype.W42);

    s.tickEpoch(); // 300 -> 301: POOLREAP, THEN SNAP

    assertEquals(
        List.of(HexFormat.of().formatHex(BIG), HexFormat.of().formatHex(SMALL)),
        seatedPoolIds(s),
        "the reaped pool is out of the frozen pool set, so seat 1 goes to the next pool down —"
            + " every index at or below the vacated rank shifts by one");
  }

  @Test
  void theSameBoundaryUnderW35StillSeatsTheRetiringPool() {
    LedgerState s = scenario(LeiosPrototype.NONE);

    s.tickEpoch(); // 300 -> 301: SNAP, THEN POOLREAP

    assertEquals(
        List.of(HexFormat.of().formatHex(BIG), HexFormat.of().formatHex(MID)),
        seatedPoolIds(s),
        "Conway's order keeps the retiring pool in the mark's pool set, so it keeps seat 1 for"
            + " the epoch that mark governs — the deployed behaviour, left untouched");
  }

  /**
   * The seat index a vote carries really does move: SMALL is unseated under w35, seat 1 under w36.
   */
  @Test
  void theVacatedSeatIndexIsReusedNotLeftEmpty() {
    LedgerState w35 = scenario(LeiosPrototype.NONE);
    LedgerState w36 = scenario(LeiosPrototype.W42);
    w35.tickEpoch();
    w36.tickEpoch();

    assertEquals(2, seatedPoolIds(w35).size(), "a full committee either way");
    assertEquals(2, seatedPoolIds(w36).size());
    assertEquals(
        HexFormat.of().formatHex(BIG),
        seatedPoolIds(w36).get(0),
        "seat 0 is unaffected — only indices at or below the vacated rank move");
    assertEquals(
        -1,
        seatedPoolIds(w35).indexOf(HexFormat.of().formatHex(SMALL)),
        "under w35 SMALL has no seat at all");
    assertEquals(
        1,
        seatedPoolIds(w36).indexOf(HexFormat.of().formatHex(SMALL)),
        "under w36 it holds the index a w35 bean would resolve to the reaped pool's key");
  }
}
