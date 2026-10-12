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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * FS-J2: {@link LedgerState#dryRun} runs a transition inside a scratch undo frame, hands back what
 * was read on the result, and puts the state back. The block judge uses it to read the state after
 * an epoch transition that the fold has not applied yet.
 */
final class Regression_fs_j2_dry_run_puts_the_state_back {

  private static final HexFormat HEX = HexFormat.of();
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final byte[] POOL = filled(28, 0xA1);
  private static final Credential K = Credential.keyHash(filled(28, 0x4B));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Epoch 3; pool A made the blocks of the previous epoch and pays its leader reward to K. */
  private static LedgerState state() {
    LedgerState s = new LedgerState();
    StakeSnapshot snap = new StakeSnapshot(Map.of(K, 1_000_000_000_000L), Map.of(K, POOL));
    s.seedSnapshots(snap, snap, snap, 3L);
    s.seedPots(new Pots(7_000_000_000L, 14_999_999_099_000_000L, 0L));
    s.seedRewardParams(new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150));
    s.seedPoolParams(
        Map.of(
            HEX.formatHex(POOL),
            new PoolParameters(
                0L,
                170_000_000L,
                Ratio.ZERO,
                K,
                List.of(),
                List.of(),
                Optional.empty(),
                Optional.empty(),
                Optional.empty())));
    s.seedBlocksPrevEpoch(Map.of(HEX.formatHex(POOL), 30L));
    s.seedRegisteredStake(List.of(K));
    s.seedDelegations(Map.of(K, POOL));
    s.seedRewards(Map.of(K, 5_000_000L));
    return s;
  }

  private static void tick(LedgerState s) {
    RewardsCalculator.Result update = s.computeRewardUpdate(20, 100, MAX_SUPPLY).orElseThrow();
    s.tickEpoch(update);
  }

  private static byte[] checkpoint(LedgerState s) {
    return LedgerStateCheckpointCodec.encode(s.snapshot());
  }

  @Test
  void theReadSeesTheTransitionAndTheStateIsPutBack() {
    LedgerState s = state();
    s.enableJournal(10);
    byte[] before = checkpoint(s);

    Optional<long[]> read =
        s.dryRun(() -> tick(s), () -> new long[] {s.currentEpoch(), s.rewardBalanceOf(K)});

    assertTrue(read.isPresent());
    assertEquals(4, read.get()[0], "inside the dry run the state is in the next epoch");
    assertTrue(read.get()[1] > 5_000_000L, "and K holds the reward of the boundary");
    assertEquals(3, s.currentEpoch());
    assertEquals(5_000_000L, s.rewardBalanceOf(K));
    assertArrayEquals(before, checkpoint(s));

    // The real transition after a dry run gives what it gives without one.
    LedgerState plain = state();
    plain.enableJournal(10);
    s.beginBlock(new LedgerPoint(400, filled(32, 1)));
    tick(s);
    s.commitBlock();
    plain.beginBlock(new LedgerPoint(400, filled(32, 1)));
    tick(plain);
    plain.commitBlock();
    assertArrayEquals(checkpoint(plain), checkpoint(s));
    assertEquals(read.get()[1], s.rewardBalanceOf(K), "the fold pays what the dry run showed");
  }

  @Test
  void aThrowInsideTheDryRunIsRethrownAfterTheUndo() {
    LedgerState s = state();
    s.enableJournal(10);
    byte[] before = checkpoint(s);

    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                s.dryRun(
                    () -> {
                      tick(s);
                      throw new IllegalStateException("after the tick");
                    },
                    () -> 0L));

    assertEquals("after the tick", thrown.getMessage());
    assertEquals(3, s.currentEpoch());
    assertArrayEquals(before, checkpoint(s));
    // No frame is left open: the next block can begin.
    s.beginBlock(new LedgerPoint(400, filled(32, 1)));
    s.commitBlock();
  }

  @Test
  void nothingRunsWithoutAJournalOrInsideAnOpenBlock() {
    AtomicBoolean ran = new AtomicBoolean();

    LedgerState unjournaled = state();
    assertEquals(Optional.empty(), unjournaled.dryRun(() -> ran.set(true), () -> 1));

    LedgerState open = state();
    open.enableJournal(10);
    open.beginBlock(new LedgerPoint(399, filled(32, 2)));
    assertEquals(Optional.empty(), open.dryRun(() -> ran.set(true), () -> 1));
    open.commitBlock();

    assertEquals(false, ran.get(), "a transition that could not be undone is never started");
  }
}
