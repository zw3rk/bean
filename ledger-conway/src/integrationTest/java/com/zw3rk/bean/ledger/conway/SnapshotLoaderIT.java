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
 * Loads protocol parameters from the real Amaru Preview epoch-646 snapshot (UTxO-HD {@code state}
 * file). Skipped unless the snapshot is present locally (it is ~9 MB and gitignored). Point this at
 * the file with {@code -Dsnapshot.state=/path/to/state}, or place it under the {@link
 * SnapshotFixtures} root.
 */
final class SnapshotLoaderIT {

  private static final String DEFAULT_STATE =
      System.getProperty(
          "snapshot.state.default",
          SnapshotFixtures.path(
              "preview/"
                  + "55900798.fa9a65c8e47415e16e1409b9876f62848f9838cfffb60172dcd980c425a7d26f/"
                  + "state"));

  @Test
  @Timeout(60)
  void loadsConwayProtocolParamsFromSnapshot() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    byte[] state = Files.readAllBytes(stateFile);
    ProtocolParams pp = SnapshotLoader.loadProtocolParams(state);
    System.out.println(
        "[SnapshotLoaderIT] Conway PParams: minFeeA=" + pp.minFeeA() + " minFeeB=" + pp.minFeeB());

    // Cardano's long-standing linear fee coefficients (Preview matches mainnet).
    assertTrue(
        pp.minFeeA() > 0 && pp.minFeeA() < 1000, "minFeeA out of sane range: " + pp.minFeeA());
    assertTrue(
        pp.minFeeB() > 10_000 && pp.minFeeB() < 10_000_000,
        "minFeeB out of sane range: " + pp.minFeeB());
  }

  @Test
  @Timeout(60)
  void loadsPraosNoncesFromSnapshot() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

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
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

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
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    Map<Credential, StakeAccount> accounts =
        SnapshotLoader.loadAccounts(Files.readAllBytes(stateFile));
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
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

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
          "[SnapshotLoaderIT] "
              + names[idx]
              + ": pools="
              + byPool.size()
              + " matchesPoolDistr="
              + matches
              + "/"
              + pd.pools().size());
      if (matches > bestMatches) {
        bestMatches = matches;
        best = idx;
      }
    }
    // Whichever snapshot PoolDistr was computed from must reproduce every pool's total.
    assertEquals(
        (long) pd.pools().size(),
        bestMatches,
        "a stake snapshot must reproduce PoolDistr exactly (best=" + names[best] + ")");
  }

  @Test
  @Timeout(60)
  void rewardAggregatesMatchRewardUpdate() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    byte[] state = Files.readAllBytes(stateFile);
    RewardParams rp = SnapshotLoader.loadRewardParams(state);
    Pots pots = SnapshotLoader.loadPots(state);
    RewardUpdate ru = SnapshotLoader.loadRewardUpdate(state);
    long blocksPrev =
        SnapshotLoader.loadBlocks(state, true).values().stream().mapToLong(Long::longValue).sum();
    long blocksCur =
        SnapshotLoader.loadBlocks(state, false).values().stream().mapToLong(Long::longValue).sum();

    // Preview global constants (amaru-kernel protocol_parameters/default.rs).
    long slotCoeffInverse = 20;
    long epochLength = 86_400;
    long maxSupply = 45_000_000_000_000_000L;
    long effective = ru.totalRewards(); // per-credential rewards actually credited

    System.out.println(
        "[SnapshotLoaderIT] rho="
            + rp.rho()
            + " tau="
            + rp.tau()
            + " a0="
            + rp.a0()
            + " nOpt="
            + rp.nOpt()
            + " reserves="
            + pots.reserves()
            + " treasury="
            + pots.treasury()
            + " fees="
            + pots.fees()
            + " blocksPrev="
            + blocksPrev
            + " blocksCur="
            + blocksCur);

    // ssFee must equal the fees the reward update consumed (deltaFees, sign aside).
    assertEquals(
        Math.abs(ru.deltaFees()), pots.fees(), "ssFee must equal the reward update's deltaFees");

    // The reward identities, computed for each candidate block source. The epoch's
    // efficiency caps at 1, so over-production leaves incentives = rho * reserves.
    for (long blocks : new long[] {blocksCur, blocksPrev}) {
      Ratio eff = Rewards.efficiency(Math.max(1, blocks), slotCoeffInverse, epochLength);
      long incentives = Rewards.incentives(eff, rp.rho(), pots.reserves());
      long total = incentives + pots.fees();
      long treasuryTax = Rewards.treasuryTax(rp.tau(), total);
      long available = total - treasuryTax;
      long deltaReserves = incentives + effective - available;
      System.out.println(
          "[SnapshotLoaderIT] blocks="
              + blocks
              + " eff="
              + eff
              + " incentives="
              + incentives
              + " total="
              + total
              + " treasuryTax="
              + treasuryTax
              + " deltaReserves="
              + deltaReserves
              + " (oracle deltaT="
              + ru.deltaTreasury()
              + " deltaR="
              + ru.deltaReserves()
              + ")");
    }

    // The reward update rewards the epoch whose blocks are in nesBprev (the epoch
    // that completed before the calculation began). Locking to that block count:
    // treasury tax equals the oracle's deltaTreasury, and the reserve outflow —
    // the monetary expansion drawn out (incentives) net of the undistributed rewards
    // that flow back (available - effective) — must match the oracle's positive deltaReserves.
    Ratio eff = Rewards.efficiency(Math.max(1, blocksPrev), slotCoeffInverse, epochLength);
    long incentives = Rewards.incentives(eff, rp.rho(), pots.reserves());
    long total = incentives + pots.fees();
    long treasuryTax = Rewards.treasuryTax(rp.tau(), total);
    long available = total - treasuryTax;
    long deltaReserves =
        incentives + effective - available; // = incentives - (available - effective)
    assertEquals(
        ru.deltaTreasury(), treasuryTax, "treasury tax must equal the oracle deltaTreasury");
    assertEquals(
        ru.deltaReserves(), deltaReserves, "reserve delta must match the oracle deltaReserves");
    assertTrue(
        maxSupply - pots.reserves() > 0, "total stake (maxSupply - reserves) must be positive");
  }

  @Test
  @Timeout(120)
  void perCredentialRewardsMatchRewardUpdate() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    byte[] state = Files.readAllBytes(stateFile);
    RewardUpdate ru = SnapshotLoader.loadRewardUpdate(state);
    Assumptions.assumeTrue(ru.complete(), "reward update must be complete to serve as the oracle");

    // The reward calculation uses the `go` snapshot (stake distribution + pool
    // parameters), the previous epoch's blocks (nesBprev), and the current pots.
    StakeSnapshot go = SnapshotLoader.loadStakeSnapshot(state, 2);
    Map<String, PoolParameters> pools = SnapshotLoader.loadPoolParameters(state, 2);
    Map<String, Long> blocks = SnapshotLoader.loadBlocks(state, true);
    Pots pots = SnapshotLoader.loadPots(state);
    RewardParams rp = SnapshotLoader.loadRewardParams(state);

    RewardsCalculator.Result result =
        RewardsCalculator.compute(
            // sigma-7b: the snapshot-loaded pots.fees() IS the value this cross-check was proven
            // byte-exact with; pass it explicitly now that the calculator takes the frozen ssFee.
            go, pools, blocks, pots, pots.fees(), rp, 20, 86_400, 45_000_000_000_000_000L);

    Map<Credential, Long> expected = ru.rewardsByCredential();
    Map<Credential, Long> actual = result.rewards();
    long matches =
        expected.entrySet().stream()
            .filter(e -> e.getValue().equals(actual.get(e.getKey())))
            .count();
    long missing = expected.keySet().stream().filter(k -> !actual.containsKey(k)).count();
    long extra = actual.keySet().stream().filter(k -> !expected.containsKey(k)).count();
    System.out.println(
        "[SnapshotLoaderIT] perCred: oracle="
            + expected.size()
            + " computed="
            + actual.size()
            + " matches="
            + matches
            + " missing="
            + missing
            + " extra="
            + extra
            + " effective="
            + result.effectiveRewards()
            + " oracleEffective="
            + ru.totalRewards());
    expected.entrySet().stream()
        .filter(e -> !e.getValue().equals(actual.get(e.getKey())))
        .limit(6)
        .forEach(
            e ->
                System.out.println(
                    "  mismatch "
                        + e.getKey()
                        + " oracle="
                        + e.getValue()
                        + " computed="
                        + actual.get(e.getKey())));

    assertEquals(expected.size(), matches, "every credential's reward must match the node oracle");
    assertEquals(0, extra, "no credentials beyond the oracle's set");
    assertEquals(ru.deltaTreasury(), result.deltaTreasury(), "deltaTreasury must match the oracle");
    assertEquals(ru.deltaReserves(), result.deltaReserves(), "deltaReserves must match the oracle");
  }

  @Test
  @Timeout(60)
  void loadsRewardUpdateFromSnapshot() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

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
      assertTrue(
          ru.rewardsByCredential().size() > 0, "a complete update should credit some accounts");
      assertTrue(ru.totalRewards() > 0, "a complete update should distribute some rewards");
    }
  }

  @Test
  @Timeout(60)
  void loadsStakePoolMetadataFromSnapshot() throws IOException {
    Path stateFile = Path.of(System.getProperty("snapshot.state", DEFAULT_STATE));
    Assumptions.assumeTrue(
        Files.isRegularFile(stateFile), "snapshot state file not present: " + stateFile);

    byte[] state = Files.readAllBytes(stateFile);
    Map<String, Cert.PoolRegister.MetadataRef> meta = SnapshotLoader.loadStakePoolMetadata(state);
    System.out.println("[SnapshotLoaderIT] pools with metadata=" + meta.size());
    meta.entrySet().stream()
        .limit(5)
        .forEach(e -> System.out.println("  " + e.getKey() + " -> " + e.getValue().url()));

    // Many Preview pools register a SMASH metadata anchor; a mis-decode would throw or yield
    // garbage URLs / wrong-length hashes. This pins the StrictMaybe PoolMetadata encoding.
    assertTrue(meta.size() > 5, "Preview has many pools with metadata, got " + meta.size());
    meta.values()
        .forEach(
            m -> {
              assertEquals(32, m.hash().length, "metadata hash must be Blake2b-256 (32 bytes)");
              assertFalse(m.url().isBlank(), "metadata url must be non-blank");
              assertTrue(m.url().length() < 200, "metadata url must be a sane length: " + m.url());
            });
  }
}
