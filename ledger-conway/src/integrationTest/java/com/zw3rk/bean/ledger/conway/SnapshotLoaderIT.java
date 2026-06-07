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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Loads protocol parameters from the real Amaru Preview epoch-646 snapshot
 * (UTxO-HD {@code state} file). Skipped unless the snapshot is present locally
 * (it is ~9 MB and gitignored). Point this at the file with
 * {@code -Dsnapshot.state=/path/to/state}.
 */
final class SnapshotLoaderIT {

  private static final String DEFAULT_STATE =
      "/Users/angerman/Projects/iohk/cardano-bean/snapshots/preview/"
          + "55900798.fa9a65c8e47415e16e1409b9876f62848f9838cfffb60172dcd980c425a7d26f/state";

  @Test
  @Timeout(60)
  void loadsConwayProtocolParamsFromSnapshot() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    byte[] state = Files.readAllBytes(stateFile);
    ProtocolParams pp = SnapshotLoader.loadProtocolParams(state);
    System.out.println("[SnapshotLoaderIT] Conway PParams: minFeeA=" + pp.minFeeA() + " minFeeB=" + pp.minFeeB());

    // Cardano's long-standing linear fee coefficients (Preview matches mainnet).
    assertTrue(pp.minFeeA() > 0 && pp.minFeeA() < 1000, "minFeeA out of sane range: " + pp.minFeeA());
    assertTrue(
        pp.minFeeB() > 10_000 && pp.minFeeB() < 10_000_000, "minFeeB out of sane range: " + pp.minFeeB());
  }

  @Test
  @Timeout(60)
  void loadsPraosNoncesFromSnapshot() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    PraosNonces nonces = SnapshotLoader.loadNonces(Files.readAllBytes(stateFile));
    System.out.println(
        "[SnapshotLoaderIT] epoch="
            + nonces.epoch()
            + " evolving="
            + nonces.evolving()
            + " candidate="
            + nonces.candidate());

    // Walking the headerState telescope correctly yields concrete 32-byte nonces;
    // a mis-walk would throw (CBOR mismatch) or land on neutral/wrong-length.
    assertFalse(nonces.epoch().isNeutral(), "epoch nonce must be concrete mid-chain");
    assertEquals(32, nonces.epoch().value().length);
    assertFalse(nonces.evolving().isNeutral());
    assertEquals(32, nonces.evolving().value().length);
    assertFalse(nonces.candidate().isNeutral());
    assertEquals(32, nonces.candidate().value().length);
  }

  @Test
  @Timeout(60)
  void loadsPoolDistributionFromSnapshot() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    PoolDistribution pd = SnapshotLoader.loadPoolDistr(Files.readAllBytes(stateFile));
    double sum = pd.totalRelativeStake();
    System.out.println(
        "[SnapshotLoaderIT] pools="
            + pd.pools().size()
            + " totalActiveStake="
            + pd.totalActiveStake()
            + " sumRelativeStake="
            + sum);

    assertTrue(pd.pools().size() > 10, "Preview has many pools, got " + pd.pools().size());
    assertTrue(pd.totalActiveStake() > 0, "total active stake must be positive");
    // The per-pool relative stakes partition the active stake, so they sum to ~1.0
    // — a strong check that the Conway PoolDistr layout decoded correctly.
    assertTrue(Math.abs(sum - 1.0) < 1e-6, "relative stakes must sum to ~1, got " + sum);
  }

  @Test
  @Timeout(60)
  void loadsStakeAccountsFromSnapshot() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    Map<Credential, StakeAccount> accounts = SnapshotLoader.loadAccounts(Files.readAllBytes(stateFile));
    long delegated = accounts.values().stream().filter(StakeAccount::isDelegated).count();
    long withRewards = accounts.values().stream().filter(a -> a.rewards() > 0).count();
    System.out.println(
        "[SnapshotLoaderIT] accounts="
            + accounts.size()
            + " delegated="
            + delegated
            + " withRewards="
            + withRewards);

    // A correct walk to DState.dsAccounts yields many accounts, some delegated to
    // 28-byte pool ids; a mis-walk would throw or produce garbage.
    assertTrue(accounts.size() > 10, "should have many stake accounts, got " + accounts.size());
    assertTrue(delegated > 0, "some accounts must delegate to a pool");
    accounts.values().stream()
        .filter(StakeAccount::isDelegated)
        .forEach(a -> assertEquals(28, a.poolDelegation().length, "pool id must be 28 bytes"));
  }

  @Test
  @Timeout(60)
  void stakeSnapshotAggregatesToPoolDistr() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    byte[] state = Files.readAllBytes(stateFile);
    PoolDistribution pd = SnapshotLoader.loadPoolDistr(state);
    HexFormat hex = HexFormat.of();
    String[] names = {"mark", "set", "go"};
    int best = -1;
    long bestMatches = -1;
    for (int idx = 0; idx < 3; idx++) {
      Map<String, Long> byPool = SnapshotLoader.loadStakeSnapshot(state, idx).stakeByPool();
      long matches =
          pd.pools().stream()
              .filter(ps -> byPool.getOrDefault(hex.formatHex(ps.poolId()), 0L) == ps.totalStake())
              .count();
      System.out.println(
          "[SnapshotLoaderIT] " + names[idx] + ": pools=" + byPool.size() + " matchesPoolDistr=" + matches + "/" + pd.pools().size());
      if (matches > bestMatches) {
        bestMatches = matches;
        best = idx;
      }
    }
    // Whichever snapshot PoolDistr was computed from must reproduce every pool's total.
    assertEquals(
        (long) pd.pools().size(), bestMatches, "a stake snapshot must reproduce PoolDistr exactly (best=" + names[best] + ")");
  }

  @Test
  @Timeout(60)
  void loadsRewardUpdateFromSnapshot() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    RewardUpdate ru = SnapshotLoader.loadRewardUpdate(Files.readAllBytes(stateFile));
    System.out.println(
        "[SnapshotLoaderIT] rewardUpdate complete="
            + ru.complete()
            + " deltaTreasury="
            + ru.deltaTreasury()
            + " deltaReserves="
            + ru.deltaReserves()
            + " deltaFees="
            + ru.deltaFees()
            + " creds="
            + ru.rewardsByCredential().size()
            + " totalRewards="
            + ru.totalRewards());

    // Probe: if the update is complete it is our reward oracle (per-credential
    // reward totals). If pulsing/absent, we'd need the cardano-node oracle instead.
    if (ru.complete()) {
      assertTrue(ru.rewardsByCredential().size() > 0, "a complete update should credit some accounts");
      assertTrue(ru.totalRewards() > 0, "a complete update should distribute some rewards");
    }
  }
}
