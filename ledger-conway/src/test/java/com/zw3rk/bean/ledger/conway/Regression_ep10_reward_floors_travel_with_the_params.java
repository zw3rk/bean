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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * EP10: the major-12 reward floors ({@link RewardParams#minPoolCost}, {@link
 * RewardParams#minPoolMargin}) reach the reward calculation from every source of reward parameters
 * and survive a checkpoint: the served protocol-parameter array (entry 12 the protocol version,
 * entry 13 {@code minPoolCost}, entry {@code Enact.arrayIndexForUpdateKey(39)} {@code
 * minPoolMargin}), an enacted update (keys 16 and 39), and the checkpoint codec.
 */
final class Regression_ep10_reward_floors_travel_with_the_params {

  private static final Ratio W51_MARGIN = Ratio.of(3, 200);
  private static final long W51_COST = 170_000_000L;

  private static void ratio(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  /**
   * A served PParams positional array of {@code length} entries (31 Conway, 54 Dijkstra): nOpt 500,
   * a0 3/10, rho 3/1000, tau 1/5, protocol {@code [major, 0]}, {@code minPoolCost} 170 ADA, a null
   * leverage (35) and {@code minPoolMargin} 3/200 (36); every other entry a filler 0.
   */
  private static byte[] array(int length, long major, boolean indefinite) {
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(length);
    }
    for (int i = 0; i < length; i++) {
      switch (i) {
        case 8 -> w.writeUInt(500);
        case 9 -> ratio(w, 3, 10);
        case 10 -> ratio(w, 3, 1000);
        case 11 -> ratio(w, 1, 5);
        case 12 -> w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
        case 13 -> w.writeUInt(W51_COST);
        case 35 -> w.writeNull();
        case 36 -> ratio(w, 3, 200);
        default -> w.writeUInt(0);
      }
    }
    if (indefinite) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  /** (+) A Dijkstra array at major 12 yields the floors, definite or indefinite. */
  @Test
  void aMajor12DijkstraArrayCarriesTheFloors() {
    for (boolean indefinite : new boolean[] {false, true}) {
      RewardParams rp = SnapshotLoader.rewardParamsFromArray(array(54, 12, indefinite));
      assertTrue(rp.hasRewardFloors(), "indefinite=" + indefinite);
      assertEquals(W51_COST, rp.minPoolCost());
      assertEquals(0, W51_MARGIN.compareTo(rp.minPoolMargin()));
      assertNull(rp.maxPledgeLeverage(), "the null leverage stays unset");
      assertEquals(500L, rp.nOpt());
      assertEquals(0, Ratio.of(3, 1000).compareTo(rp.rho()));
    }
  }

  /** (-) Below major 12 ({@code clamp = const}) there are no floors, whatever the width. */
  @Test
  void belowMajor12ThereAreNoFloors() {
    assertFalse(SnapshotLoader.rewardParamsFromArray(array(54, 11, false)).hasRewardFloors());
    assertFalse(SnapshotLoader.rewardParamsFromArray(array(31, 10, false)).hasRewardFloors());
    assertFalse(SnapshotLoader.rewardParamsFromArray(array(31, 10, true)).hasRewardFloors());
  }

  /**
   * (+) At major 12 a Conway-width array (no margin slot) still floors the cost; the margin floor
   * is {@code ppMinPoolMarginG}'s {@code minBound}, 0. An array that ends before {@code
   * minPoolCost} carries no floors to read.
   */
  @Test
  void aMajor12ConwayWidthArrayFloorsTheCostOnly() {
    for (boolean indefinite : new boolean[] {false, true}) {
      RewardParams rp = SnapshotLoader.rewardParamsFromArray(array(31, 12, indefinite));
      assertTrue(rp.hasRewardFloors(), "indefinite=" + indefinite);
      assertEquals(W51_COST, rp.minPoolCost());
      assertEquals(0, Ratio.ZERO.compareTo(rp.minPoolMargin()));
    }
    assertFalse(SnapshotLoader.rewardParamsFromArray(array(13, 12, false)).hasRewardFloors());
  }

  /** (+) An enacted key 39 / key 16 moves the floors in force; the rest carry over. */
  @Test
  void enactedKeys16And39MoveTheFloors() {
    RewardParams base =
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500)
            .withRewardFloors(W51_COST, W51_MARGIN);
    RewardParams margin = EnactedParamUpdate.decode(map39(1, 50)).overlay(base);
    assertEquals(0, Ratio.of(1, 50).compareTo(margin.minPoolMargin()));
    assertEquals(W51_COST, margin.minPoolCost());
    RewardParams cost = EnactedParamUpdate.decode(map16(340_000_000L)).overlay(base);
    assertEquals(340_000_000L, cost.minPoolCost());
    assertEquals(0, W51_MARGIN.compareTo(cost.minPoolMargin()));
    RewardParams rho = EnactedParamUpdate.decode(map10(6, 1000)).overlay(base);
    assertEquals(W51_COST, rho.minPoolCost(), "an update of another key keeps the floors");
    assertEquals(0, W51_MARGIN.compareTo(rho.minPoolMargin()));
    assertTrue(EnactedParamUpdate.decode(map39(1, 50)).touchesRewardParams());
  }

  /** (-) Below major 12 a key-16 update moves no reward: the base has no floors to replace. */
  @Test
  void aKey16UpdateBelowMajor12AddsNoFloor() {
    RewardParams base = new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500);
    assertFalse(EnactedParamUpdate.decode(map16(340_000_000L)).overlay(base).hasRewardFloors());
  }

  private static byte[] map16(long cost) {
    return new CborWriter().writeMapHeader(1).writeUInt(16).writeUInt(cost).toByteArray();
  }

  private static byte[] map39(long num, long den) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(39);
    ratio(w, num, den);
    return w.toByteArray();
  }

  private static byte[] map10(long num, long den) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(10);
    ratio(w, num, den);
    return w.toByteArray();
  }

  // ---- the checkpoint ------------------------------------------------------------------------

  private static final byte[] POOL = filled(28, 0xAA);
  private static final Credential OWNER = new Credential(false, filled(28, 0x01));

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static LedgerState state(RewardParams current, RewardParams staged) {
    StakeSnapshot go = new StakeSnapshot(Map.of(OWNER, 1_000_000_000_000L), Map.of(OWNER, POOL));
    LedgerState s = new LedgerState();
    s.seedSnapshots(go, go, go, 100L);
    s.seedDelegations(Map.of(OWNER, POOL));
    s.seedRegisteredStake(List.of(OWNER));
    s.seedPoolParams(
        Map.of(
            HexFormat.of().formatHex(POOL),
            new PoolParameters(
                0L, 340_000_000L, Ratio.of(1, 100), OWNER, List.of(OWNER), List.of())));
    s.seedPots(new Pots(0L, 8_000_000_000_000_000L, 5_000L));
    s.seedRewardParams(current);
    if (staged != null) {
      s.stageRewardParams(s.currentEpoch(), staged);
    }
    return s;
  }

  private static void roundTrips(RewardParams current, RewardParams staged) {
    LedgerState s = state(current, staged);
    byte[] cbor = LedgerStateCheckpointCodec.encode(s.snapshot());
    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(cbor));
    assertEquals(current, restored.snapshot().rewardParams().orElseThrow(), "current floors");
    assertEquals(s.snapshot().stagedRewardParams(), restored.snapshot().stagedRewardParams());
    assertArrayEquals(cbor, LedgerStateCheckpointCodec.encode(restored.snapshot()));
  }

  /** (+) Floors with and without a leverage cap, current and staged, survive a checkpoint. */
  @Test
  void floorsSurviveACheckpoint() {
    RewardParams plain = new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500);
    RewardParams floored = plain.withRewardFloors(W51_COST, W51_MARGIN);
    RewardParams leveled =
        new RewardParams(
                Ratio.of(6, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500, Ratio.ZERO, Ratio.of(2, 1))
            .withRewardFloors(340_000_000L, Ratio.of(1, 50));
    roundTrips(floored, null);
    roundTrips(floored, leveled);
    roundTrips(leveled, floored);
    roundTrips(plain, floored);
    roundTrips(floored, plain.withRewardFloors(0L, Ratio.ZERO));
  }
}
