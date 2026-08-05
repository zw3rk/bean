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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * σ-7 / #156 — <b>a pool that retired between the freeze and the snapshot must keep its σ.</b>
 *
 * <p>cardano-ledger computes {@code nesPd} from the snapshot's <em>own</em> frozen pool set
 * ({@code ssStakePoolsSnapShot}, {@code calculatePoolDistr'}), never from the current registration
 * state — so a pool that retires after the freeze keeps its {@code nesPd} entry for the two epochs
 * the snapshot governs. {@link StakeSnapshots#distributionOf} implements that rule (WP12), but only
 * when the {@link StakeSnapshot} carries a frozen pool set; {@link
 * SnapshotLoader#loadStakeSnapshot} used to drop the snapshot's second field, so a
 * <b>bootstrap-loaded</b> snapshot arrived with {@code poolVrfs == null} and fell back to the live
 * registration map.
 *
 * <p>That fallback is not a harmless narrowing: {@code distributionOf} sums the denominator over
 * <em>all</em> pools <em>before</em> it filters, so a dropped pool's delegated stake still inflates
 * every other pool's denominator while the dropped pool itself gets <b>σ = 0</b> — and every header
 * it issues is false-rejected for two whole epochs, which is precisely the #156 wedge signature.
 *
 * <p>Measured on the real mainnet bootstrap snapshot at slot 192 838 212 (the one node-1 seeded
 * from): 155 of {@code nesPd}'s 2851 pools were dropped, <b>4 of them carrying real stake</b> — up
 * to 215 000 573 476 lovelace. {@code 071a9abfe} had recorded the same 155 and concluded from the
 * matching totals that they must all be zero-stake; the totals match anyway, exactly because the
 * denominator is summed before the filter.
 */
final class Regression_156_snapshot_frozen_pool_set_keeps_sigma {

  private static final HexFormat HEX = HexFormat.of();

  /** Still registered when the snapshot was taken. */
  private static final byte[] LIVE_POOL = fill((byte) 0x11);

  /** Registered at the freeze, retired before the snapshot — absent from the live pool map. */
  private static final byte[] RETIRED_POOL = fill((byte) 0x22);

  private static final byte[] LIVE_VRF = fill32((byte) 0xAA);
  private static final byte[] RETIRED_VRF = fill32((byte) 0xBB);

  private static final byte[] STAKER_A = fill((byte) 0x01);
  private static final byte[] STAKER_B = fill((byte) 0x02);

  private static final long LIVE_STAKE = 900_000L;
  private static final long RETIRED_STAKE = 100_000L;

  @Test
  @DisplayName("the loaded snapshot carries its own frozen pool set, not null")
  void loadedSnapshotCarriesItsFrozenPoolSet() {
    StakeSnapshot snapshot = SnapshotLoader.loadStakeSnapshot(state(), 0);
    assertNotNull(
        snapshot.poolVrfs(),
        "a bootstrap-loaded snapshot must carry ssStakePoolsSnapShot — a null pool set silently"
            + " re-enables the live-registration fallback this regression is about");
    assertEquals(2, snapshot.poolVrfs().size(), "both frozen pools are in the set");
    assertTrue(
        snapshot.poolVrfs().containsKey(HEX.formatHex(RETIRED_POOL)),
        "including the one that retired after the freeze");
    assertEquals(
        HEX.formatHex(RETIRED_VRF),
        HEX.formatHex(snapshot.poolVrfs().get(HEX.formatHex(RETIRED_POOL))),
        "and its VRF key hash is the one frozen with the snapshot");
  }

  /**
   * <b>The failing case.</b> The live registration map no longer lists the retired pool. Before the
   * fix, {@code distributionOf} fell back to that map, dropped the pool, and left its stake in the
   * denominator — σ = 0 for a pool that cardano-node's {@code nesPd} still credits with 10 % of the
   * chain.
   */
  @Test
  @DisplayName("a pool retired since the freeze keeps its σ (it is in the snapshot's frozen set)")
  void aPoolRetiredSinceTheFreezeKeepsItsSigma() {
    StakeSnapshot snapshot = SnapshotLoader.loadStakeSnapshot(state(), 0);
    // The LIVE registration map: the retired pool is gone from it.
    Map<String, byte[]> live = Map.of(HEX.formatHex(LIVE_POOL), LIVE_VRF);

    PoolDistribution pd = StakeSnapshots.distributionOf(snapshot, live);
    assertEquals(
        LIVE_STAKE + RETIRED_STAKE,
        pd.totalActiveStake(),
        "the denominator is the sum over every pool in the snapshot, filtered or not");
    assertEquals(2, pd.pools().size(), "both frozen pools must appear in the distribution");
    PoolDistribution.PoolStake retired =
        pd.pools().stream()
            .filter(p -> HEX.formatHex(p.poolId()).equals(HEX.formatHex(RETIRED_POOL)))
            .findFirst()
            .orElseThrow(
                () ->
                    new AssertionError(
                        "the retired pool is absent from the distribution: its σ is 0 and every"
                            + " header it issues would be false-rejected, while its stake still"
                            + " inflates every other pool's denominator"));
    assertEquals(RETIRED_STAKE, retired.stakeNumerator(), "with its full frozen stake");
    assertEquals(
        LIVE_STAKE + RETIRED_STAKE, retired.stakeDenominator(), "over the unfiltered total");
  }

  /**
   * <b>The correct case is not a regression for the live pool.</b> The pool that is in both the
   * frozen set and the live map keeps exactly the σ it had before, so the fix cannot move any
   * still-registered pool's leadership threshold.
   */
  @Test
  @DisplayName("a still-registered pool's σ is unchanged by the frozen-set filter")
  void aStillRegisteredPoolsSigmaIsUnchanged() {
    StakeSnapshot snapshot = SnapshotLoader.loadStakeSnapshot(state(), 0);
    PoolDistribution pd =
        StakeSnapshots.distributionOf(
            snapshot, Map.of(HEX.formatHex(LIVE_POOL), LIVE_VRF));
    PoolDistribution.PoolStake liveStake =
        pd.pools().stream()
            .filter(p -> HEX.formatHex(p.poolId()).equals(HEX.formatHex(LIVE_POOL)))
            .findFirst()
            .orElseThrow();
    assertEquals(LIVE_STAKE, liveStake.stakeNumerator());
    assertEquals(LIVE_STAKE + RETIRED_STAKE, liveStake.stakeDenominator());
    assertEquals(
        HEX.formatHex(LIVE_VRF),
        HEX.formatHex(liveStake.vrfKeyHash()),
        "and it keeps its VRF key");
  }

  /**
   * A snapshot whose {@code SnapShot} second field is unreadable must degrade to the legacy
   * fallback rather than fail the whole bootstrap — a corrupt pool set costs σ precision, an
   * exception costs the node.
   */
  @Test
  @DisplayName("an unreadable frozen pool set degrades to the legacy fallback, it does not throw")
  void anUnreadableFrozenPoolSetDegradesToTheLegacyFallback() {
    StakeSnapshot snapshot = SnapshotLoader.loadStakeSnapshot(stateWithBrokenPoolSet(), 0);
    assertEquals(null, snapshot.poolVrfs(), "the pool set is dropped, not half-read");
    assertEquals(2, snapshot.stakeByPool().size(), "and the stake half is still complete");
  }

  // --- a minimal ledger state whose Snapshots[0] is the SnapShot under test --------------------

  private static byte[] state() {
    return state(true);
  }

  private static byte[] stateWithBrokenPoolSet() {
    return state(false);
  }

  /**
   * {@code [1, [ledgerStateTelescope, headerState]]} down to {@code EpochState[2] = Snapshots =
   * [mark, set, go, fee]}, with {@code mark = [{cred => [coin, poolId]}, {poolId => PoolParams}]}.
   * {@code PoolParams} is the stored 5-field prefix whose index 4 is the VRF key hash (the field
   * order {@code SnapshotLoader.readPoolParams} documents).
   */
  private static byte[] state(boolean wellFormedPoolSet) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1) // snapshot encoding version
            .writeArrayHeader(1) // [ledgerState] (headerState omitted; never read)
            .writeArrayHeader(1) // telescope: one arm, the current era
            .writeArrayHeader(2) // current era = [bound, versioned]
            .writeUInt(0) // bound (skipped)
            .writeArrayHeader(2)
            .writeUInt(2) // versioned = [2, shelleyLedgerState]
            .writeArrayHeader(2)
            .writeUInt(0) // shelleyLedgerState = [tip(skipped), NewEpochState]
            .writeArrayHeader(4)
            .writeUInt(0) // nesEL
            .writeUInt(0) // nesBprev
            .writeUInt(0) // nesBcur
            .writeArrayHeader(3) // EpochState = [AccountState, LedgerState, Snapshots]
            .writeUInt(0) // AccountState (skipped)
            .writeUInt(0) // LedgerState (skipped)
            .writeArrayHeader(4); // Snapshots = [mark, set, go, fee]
    writeSnapShot(w, wellFormedPoolSet);
    writeSnapShot(w, wellFormedPoolSet); // set
    writeSnapShot(w, wellFormedPoolSet); // go
    return w.writeUInt(0).toByteArray(); // fee
  }

  private static void writeSnapShot(CborWriter w, boolean wellFormedPoolSet) {
    w.writeArrayHeader(2)
        .writeMapHeader(2)
        // {credential => [coin, poolId]}
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(STAKER_A)
        .writeArrayHeader(2)
        .writeUInt(LIVE_STAKE)
        .writeBytes(LIVE_POOL)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(STAKER_B)
        .writeArrayHeader(2)
        .writeUInt(RETIRED_STAKE)
        .writeBytes(RETIRED_POOL);
    if (!wellFormedPoolSet) {
      w.writeUInt(0); // not a map at all — the pool set must be dropped, not half-read
      return;
    }
    w.writeMapHeader(2);
    writePoolParams(w, LIVE_POOL, LIVE_VRF);
    writePoolParams(w, RETIRED_POOL, RETIRED_VRF);
  }

  /** {@code poolId => [poolStake, relativeStake, owners, otherStake, vrf]}. */
  private static void writePoolParams(CborWriter w, byte[] poolId, byte[] vrf) {
    w.writeBytes(poolId)
        .writeArrayHeader(5)
        .writeUInt(0) // 0 pool stake
        .writeUInt(0) // 1 relative stake
        .writeArrayHeader(0) // 2 owners
        .writeUInt(0) // 3 other stake measure
        .writeBytes(vrf); // 4 vrf key hash
  }

  private static byte[] fill(byte b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, b);
    return out;
  }

  private static byte[] fill32(byte b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, b);
    return out;
  }
}
