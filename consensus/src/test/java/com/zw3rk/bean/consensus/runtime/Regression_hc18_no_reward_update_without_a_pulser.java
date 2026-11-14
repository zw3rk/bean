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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC18, the node's σ fold: an epoch whose last block lies inside the randomness stabilisation
 * window has no reward update. RUPD answers {@code RewardsTooEarly -> pure SNothing} for every tick
 * at or below {@code firstSlot + ceiling (4k / f)} (cardano-ledger {@code a8202cd7f3} {@code
 * Shelley/Rules/Rupd.hs:101-105, :121-123}), and NEWEPOCH applies nothing for {@code SNothing}
 * ({@code Conway/Rules/NewEpoch.hs:168-169}): the fee pot stays, reserves and treasury do not move.
 * The tracker computed and applied a full update at every boundary.
 *
 * <p>Preview's parameters: {@code k = 432}, {@code f = 1/20}, so the window is 34 560 slots of an
 * 86 400-slot epoch.
 */
final class Regression_hc18_no_reward_update_without_a_pulser {

  private static final long FEES = 1_000_000L;
  private static final long RESERVES = 10_000_000_000_000L;
  private static final long WINDOW =
      RewardsCalculator.randomnessStabilisationWindow(432, Ratio.of(1, 20));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Epoch 0 of a reward-bearing σ with fees in the pot and blocks to reward. */
  private static LedgerStateTracker tracker(boolean windowWired) {
    byte[] poolA = filled(28, 0xAA);
    String poolAHex = HexFormat.of().formatHex(poolA);
    Credential delegator = Credential.keyHash(filled(28, 0x11));
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    StakeSnapshot go =
        new StakeSnapshot(Map.of(delegator, 1_000_000_000_000L), Map.of(delegator, poolA));
    LedgerState ls = new LedgerState();
    ls.seedSnapshots(empty, empty, go, 0L);
    ls.seedPots(new Pots(0L, RESERVES, FEES));
    ls.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500));
    ls.seedPoolParams(
        Map.of(
            poolAHex,
            new PoolParameters(
                0L,
                340_000_000L,
                Ratio.of(0, 1),
                Credential.keyHash(filled(28, 0x99)),
                List.of())));
    ls.seedBlocksPrevEpoch(Map.of(poolAHex, 10L));
    LedgerStateTracker t =
        new LedgerStateTracker(
            ls, EpochSchedule.forNetwork("preview"), 20L, 86_400L, 45_000_000_000_000_000L);
    if (windowWired) {
      t.setRandomnessStabilisationWindow(WINDOW);
    }
    return t;
  }

  private static void block(LedgerStateTracker t, long slot) {
    t.applyBlock(new LedgerPoint(slot, filled(32, (int) (slot & 0x7F))), conwayBlock());
  }

  @Test
  void theWindowIsPreviewsFortyPercent() {
    assertEquals(34_560L, WINDOW);
  }

  @Test
  void anEpochWhoseLastBlockIsInsideTheWindowAppliesNoRewardUpdate() {
    LedgerStateTracker t = tracker(true);
    block(t, WINDOW); // the last block of epoch 0, at firstSlot + window: RewardsTooEarly
    block(t, 86_400L + 5L); // the first block of epoch 1 crosses the boundary

    Pots pots = t.ledgerState().pots().orElseThrow();
    assertEquals(1L, t.ledgerState().currentEpoch());
    assertEquals(FEES, pots.fees(), "no update: the fee pot is not consumed");
    assertEquals(RESERVES, pots.reserves(), "no update: no monetary expansion");
    assertEquals(0L, pots.treasury(), "no update: nothing reaches the treasury");
  }

  @Test
  void anEpochWithABlockPastTheWindowAppliesItsRewardUpdate() {
    LedgerStateTracker t = tracker(true);
    block(t, 100L);
    block(t, WINDOW + 1L); // past the window: the pulser starts (RewardsJustRight)
    block(t, 86_400L + 5L);

    Pots pots = t.ledgerState().pots().orElseThrow();
    assertEquals(0L, pots.fees(), "the update consumed the fee pot");
    assertEquals(true, pots.reserves() < RESERVES, "and expanded out of the reserves");
  }

  @Test
  void withoutTheWindowEveryBoundaryComputesAnUpdateAsBefore() {
    LedgerStateTracker t = tracker(false);
    block(t, 100L);
    block(t, 86_400L + 5L);
    assertEquals(0L, t.ledgerState().pots().orElseThrow().fees());
  }

  /** A Conway block: {@code [7, [header, [], [], {}, []]]}. */
  private static byte[] conwayBlock() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
