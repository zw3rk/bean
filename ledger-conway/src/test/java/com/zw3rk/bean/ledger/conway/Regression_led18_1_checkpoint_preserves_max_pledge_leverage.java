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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * LED18-1 — the Dijkstra CIP-50 pledge-leverage cap ({@code RewardParams.maxPledgeLeverage},
 * protocol-parameter update key 38) must survive the ledger checkpoint: a checkpoint that silently
 * dropped it would restore an unleveled state, and the very next reward calculation would pay pools
 * past their leverage cap. The leverage travels as an optional sixth element of the reward-params
 * entry (and of each staged entry), so unleveled states keep their exact 5-/6-element encoding.
 */
final class Regression_led18_1_checkpoint_preserves_max_pledge_leverage {

  private static final byte[] POOL = filled(28, 0xAA);
  private static final String POOL_HEX = HexFormat.of().formatHex(POOL);
  private static final Credential OWNER = new Credential(false, filled(28, 0x01));

  private static final RewardParams UNLEVELED =
      new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500);
  private static final RewardParams UNLEVELED_ENACTED =
      new RewardParams(Ratio.of(6, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500);
  private static final RewardParams LEVELED =
      new RewardParams(
          Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500, Ratio.ZERO, Ratio.of(2, 1));
  private static final RewardParams LEVELED_ENACTED =
      new RewardParams(
          Ratio.of(6, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500, Ratio.ZERO, Ratio.of(3, 1));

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
            POOL_HEX,
            new PoolParameters(
                0L, 340_000_000L, Ratio.of(1, 100), OWNER, List.of(OWNER), List.of())));
    s.seedPots(new Pots(0L, 8_000_000_000_000_000L, 5_000L));
    s.seedRewardParams(current);
    if (staged != null) {
      s.stageRewardParams(s.currentEpoch(), staged);
    }
    return s;
  }

  /** The element count of top-level payload item {@code index} (3 = the reward-params entry). */
  private static long arityOfPayloadItem(byte[] cbor, int index) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    r.readArrayHeader();
    r.readTextString();
    r.readUInt();
    for (int i = 0; i < index; i++) {
      r.skipValue();
    }
    return r.readArrayHeader();
  }

  /**
   * (-) A state whose current and staged reward params both carry a leverage cap round-trips
   * losslessly: the exact ratios survive {@code encode}/{@code decode} + {@code restore}, the
   * restored state re-encodes byte-identically, and the restored cap still binds a later reward
   * calculation.
   */
  @Test
  void leveledCurrentAndStagedParamsRoundTripLosslessly() {
    LedgerState s = state(LEVELED, LEVELED_ENACTED);
    assertEquals(
        Map.of(s.currentEpoch(), LEVELED_ENACTED),
        s.snapshot().stagedRewardParams(),
        "precondition: the staged enactment took");
    byte[] cbor = LedgerStateCheckpointCodec.encode(s.snapshot());
    assertEquals(7L, arityOfPayloadItem(cbor, 3), "leverage + staged map: 7 elements");

    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(cbor));
    assertEquals(LEVELED, restored.snapshot().rewardParams().orElseThrow(), "current leverage");
    assertEquals(
        Map.of(s.currentEpoch(), LEVELED_ENACTED),
        restored.snapshot().stagedRewardParams(),
        "staged leverage");
    assertArrayEquals(
        cbor,
        LedgerStateCheckpointCodec.encode(restored.snapshot()),
        "the restored state re-encodes byte-identically");

    // The restored cap still binds: with pledge share pR = 1/2000 and leverage 2, sigma'
    // caps at 2/2000 = 1/1000 (below z0 = 1/500) however far the pool stake grows past it.
    Ratio leverage = restored.snapshot().rewardParams().orElseThrow().maxPledgeLeverage();
    long availableRewards = 1_000_000_000_000L;
    Ratio a0 = Ratio.of(3, 10);
    long nOpt = 500;
    long pledge = 500_000_000L;
    long totalStake = 1_000_000_000_000L;
    long stakeA = 10_000_000_000L;
    long stakeB = 20_000_000_000L;
    BigInteger cappedA =
        Rewards.optimalRewardExact(
            availableRewards, a0, nOpt, pledge, stakeA, totalStake, leverage);
    BigInteger cappedB =
        Rewards.optimalRewardExact(
            availableRewards, a0, nOpt, pledge, stakeB, totalStake, leverage);
    assertEquals(cappedA, cappedB, "stake past maxPledgeLeverage * pR earns nothing extra");
    BigInteger uncappedB =
        Rewards.optimalRewardExact(availableRewards, a0, nOpt, pledge, stakeB, totalStake, null);
    assertTrue(cappedB.compareTo(uncappedB) < 0, "the cap binds: capped < uncapped");
  }

  /**
   * (-) A leveled current with nothing staged encodes the leverage alone (6 elements) and
   * round-trips it with an empty staged map.
   */
  @Test
  void leveledCurrentWithoutStagedRoundTrips() {
    LedgerState s = state(LEVELED, null);
    byte[] cbor = LedgerStateCheckpointCodec.encode(s.snapshot());
    assertEquals(6L, arityOfPayloadItem(cbor, 3), "leverage alone: 6 elements");

    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(cbor));
    assertEquals(LEVELED, restored.snapshot().rewardParams().orElseThrow(), "current leverage");
    assertTrue(restored.snapshot().stagedRewardParams().isEmpty(), "nothing staged");
    assertArrayEquals(
        cbor, LedgerStateCheckpointCodec.encode(restored.snapshot()), "byte-identical re-encode");
  }

  /**
   * (+) An unleveled state with nothing staged keeps its exact 5-element encoding and round-trips
   * with a null leverage.
   */
  @Test
  void unleveledCurrentWithoutStagedKeepsFiveElementEncoding() {
    LedgerState s = state(UNLEVELED, null);
    byte[] cbor = LedgerStateCheckpointCodec.encode(s.snapshot());
    assertEquals(5L, arityOfPayloadItem(cbor, 3), "no leverage, nothing staged: 5 elements");

    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(cbor));
    assertEquals(UNLEVELED, restored.snapshot().rewardParams().orElseThrow());
    assertNull(
        restored.snapshot().rewardParams().orElseThrow().maxPledgeLeverage(),
        "leverage stays null");
    assertTrue(restored.snapshot().stagedRewardParams().isEmpty(), "nothing staged");
    assertArrayEquals(
        cbor, LedgerStateCheckpointCodec.encode(restored.snapshot()), "byte-identical re-encode");
  }

  /**
   * (+) An unleveled state with a staged (likewise unleveled) enactment keeps its exact 6-element
   * encoding — the sixth element is the staged map, not a leverage ratio — and round-trips with
   * null leverages.
   */
  @Test
  void unleveledCurrentWithStagedKeepsSixElementEncoding() {
    LedgerState s = state(UNLEVELED, UNLEVELED_ENACTED);
    byte[] cbor = LedgerStateCheckpointCodec.encode(s.snapshot());
    assertEquals(6L, arityOfPayloadItem(cbor, 3), "staged map alone: 6 elements");

    LedgerState restored = new LedgerState();
    restored.restore(LedgerStateCheckpointCodec.decode(cbor));
    assertEquals(UNLEVELED, restored.snapshot().rewardParams().orElseThrow());
    assertNull(
        restored.snapshot().rewardParams().orElseThrow().maxPledgeLeverage(),
        "leverage stays null");
    assertEquals(
        Map.of(s.currentEpoch(), UNLEVELED_ENACTED),
        restored.snapshot().stagedRewardParams(),
        "the staged enactment survives with a null leverage");
    assertNull(
        restored.snapshot().stagedRewardParams().get(s.currentEpoch()).maxPledgeLeverage(),
        "staged leverage stays null");
    assertArrayEquals(
        cbor, LedgerStateCheckpointCodec.encode(restored.snapshot()), "byte-identical re-encode");
  }
}
