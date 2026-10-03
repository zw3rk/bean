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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The sigma dump at an epoch boundary. Active stake is the delegated stake of one snapshot.
 * Koios {@code epoch_info.active_stake} for the entered epoch is the <em>set</em> snapshot: after
 * the rotation into epoch E, {@code set} is the mark frozen at the previous boundary, which is the
 * distribution db-sync stores as {@code epoch_stake} for E. Haskell {@code deltaR} and {@code
 * deltaF} are the amounts added to the pots ({@code PulsingReward.hs} {@code invert deltaR1} and
 * {@code invert feesSS}), so they are the negations of bean's positive outflow and fees consumed.
 */
final class SigmaOracleCaptureTest {

  @Test
  void boundaryRecordsSetAsActiveStakeAndHaskellRewardSigns() {
    byte[] poolA = filled(28, 0x11);
    byte[] poolB = filled(28, 0x22);
    StakeSnapshot mark =
        new StakeSnapshot(
            Map.of(staker(1), 10L, staker(2), 30L), Map.of(staker(1), poolA, staker(2), poolB));
    StakeSnapshot set =
        new StakeSnapshot(
            Map.of(staker(1), 5L, staker(3), 7L), Map.of(staker(1), poolA));
    StakeSnapshot go =
        new StakeSnapshot(Map.of(staker(2), 9L), Map.of(staker(2), poolB));
    RewardsCalculator.Result update =
        new RewardsCalculator.Result(
            Map.of(staker(1), 4L, staker(2), 6L), 11L, 40L, 30L, Map.of());

    Map<String, Object> row =
        SigmaOracleCapture.boundary(
            1432L, 123_724_806L, mark, set, go, new Pots(1000L, 2000L, 30L), update, 9_000_000_000L);

    assertEquals(1432L, row.get("enteredEpoch"));
    assertEquals(123_724_806L, row.get("slot"));
    assertEquals(9_000_000_000L, row.get("proposalDeposits"));
    Map<String, Object> pots = map(row.get("pots"));
    assertEquals(1000L, pots.get("treasury"));
    assertEquals(2000L, pots.get("reserves"));
    assertEquals(30L, pots.get("fees"));
    Map<String, Object> reward = map(row.get("rewardUpdate"));
    assertEquals(10L, reward.get("totalRewards"));
    assertEquals(11L, reward.get("dT"));
    assertEquals(-40L, reward.get("dR"));
    assertEquals(-30L, reward.get("dF"));
    assertEquals(11L, reward.get("deltaTreasury"));
    assertEquals(40L, reward.get("deltaReservesOutflow"));
    assertEquals(30L, reward.get("feesConsumed"));
    Map<String, Object> snaps = map(row.get("snapshots"));
    assertEquals(40L, map(snaps.get("mark")).get("totalActiveStake"));
    assertEquals(2, map(snaps.get("mark")).get("poolCount"));
    assertEquals(5L, map(snaps.get("set")).get("totalActiveStake"));
    assertEquals(12L, map(snaps.get("set")).get("credentialStake"));
    assertEquals(1, map(snaps.get("set")).get("poolCount"));
    assertEquals(5L, map(map(snaps.get("set")).get("pools")).get(hex(poolA)));
    assertEquals(9L, map(snaps.get("go")).get("totalActiveStake"));
    assertEquals(5L, SigmaOracleCapture.activeStake(row));
  }

  /**
   * Koios {@code total_rewards} is what was paid. A credential absent from the apply-time
   * registration set must not be part of the compared total. Its lovelace stays visible as {@code
   * unregisteredRewards}.
   */
  @Test
  void comparedTotalCountsOnlyRewardsRegisteredAtApply() {
    RewardsCalculator.Result update =
        new RewardsCalculator.Result(Map.of(staker(1), 4L, staker(2), 6L), 11L, 40L, 30L, Map.of());
    Map<String, Object> reward = map(SigmaOracleCapture.rewardView(update, Set.of(staker(1))));
    assertEquals(4L, reward.get("totalRewards"));
    assertEquals(10L, reward.get("grossRewards"));
    assertEquals(6L, reward.get("unregisteredRewards"));
  }

  /** A watch-file line is the form {@code Credential.toString} prints, key or script. */
  @Test
  void watchLineParsesBothCredentialKinds() {
    String hex = "075bcbd44c0d938a3a604e52a16f45cad6b51a373267851dc3297fe2";
    assertEquals(
        Credential.scriptHash(HexFormat.of().parseHex(hex)),
        SigmaOracleCapture.parseCredential(" script:" + hex + " "));
    assertEquals(
        Credential.keyHash(HexFormat.of().parseHex(hex)),
        SigmaOracleCapture.parseCredential("key:" + hex));
    assertEquals("key:" + hex, SigmaOracleCapture.parseCredential("key:" + hex).toString());
    assertThrows(
        IllegalArgumentException.class, () -> SigmaOracleCapture.parseCredential("stake:" + hex));
  }

  @Test
  void absentRewardUpdateIsNullNotZero() {
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    Map<String, Object> row =
        SigmaOracleCapture.boundary(3L, 9L, empty, empty, empty, new Pots(1L, 2L, 3L), null, 0L);
    assertNull(row.get("rewardUpdate"));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Object value) {
    return (Map<String, Object>) value;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential staker(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static String hex(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }
}
