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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * SNAP29-1 — {@code loadPoolDistr} on a 6-field {@code NewEpochState} with a null pool
 * distribution.
 *
 * <p>Pinned cardano-ledger ({@code 505fa722}) writes {@code NewEpochState} with {@code
 * stashedAVVMAddresses = ()} (CBOR null) at index 5 instead of the {@code PoolDistr}, and derives
 * the distribution from the {@code SetSnapShot} ({@code State/SnapShots.hs:501-505}). {@code
 * loadPoolDistr} unconditionally read an array header there and threw {@code CborException} on such
 * snapshots. The fix falls back to {@code StakeSnapshots.distributionOf(set)} when {@code NES[5]}
 * is null.
 */
final class Regression_snap29_1_null_pool_distr_derives_from_set_snapshot {

  private static final byte[] POOL = fill((byte) 0xA1, 28);
  private static final byte[] VRF = fill((byte) 0x1A, 32);
  private static final byte[] CRED = fill((byte) 0xC3, 28);
  private static final long STAKE = 500L;

  @Test
  @DisplayName("a null NES[5] derives the distribution from the SetSnapShot")
  void nullPoolDistrFallsBackToTheSetSnapshot() {
    PoolDistribution pd = SnapshotLoader.loadPoolDistr(stateWithNullPoolDistr());

    assertEquals(1, pd.pools().size(), "the set snapshot's pool must be present");
    PoolDistribution.PoolStake pool = pd.pools().get(0);
    HexFormat hex = HexFormat.of();
    assertEquals(hex.formatHex(POOL), hex.formatHex(pool.poolId()));
    assertEquals(hex.formatHex(VRF), hex.formatHex(pool.vrfKeyHash()));
    assertEquals(STAKE, pool.totalStake());
    assertEquals(STAKE, pd.totalActiveStake());
  }

  @Test
  @DisplayName("the fallback equals the set snapshot distribution directly")
  void fallbackMatchesTheSetSnapshotDistribution() {
    byte[] state = stateWithNullPoolDistr();

    assertEquals(
        StakeSnapshots.distributionOf(SnapshotLoader.loadStakeSnapshot(state, 1), Map.of()),
        SnapshotLoader.loadPoolDistr(state),
        "the null-NES[5] path must be exactly distributionOf(set)");
  }

  /**
   * A minimal snapshot {@code state} (same envelope as {@code
   * Regression_1010_pool_stake_trailing_field_drain}) whose 6-field {@code NewEpochState} carries
   * CBOR null at index 5, with a {@code SetSnapShot} delegating {@code STAKE} to {@code POOL}
   * (frozen VRF {@code VRF}).
   */
  private static byte[] stateWithNullPoolDistr() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2); // [snapshotVersion, [ledgerState, headerState]]
    w.writeUInt(1);
    w.writeArrayHeader(2); // [ledgerState, headerState]
    w.writeArrayHeader(1); // HardForkState telescope: a single (current-era) arm
    w.writeArrayHeader(2); // current era = [bound, versionedState]
    w.writeUInt(0); // bound (skipped)
    w.writeArrayHeader(2); // versionedState = [2, shelleyLedgerState]
    w.writeUInt(2);
    w.writeArrayHeader(2); // shelleyLedgerState = [ledgerTip, NewEpochState]
    w.writeUInt(0); // ledger tip (skipped)

    w.writeArrayHeader(6); // NewEpochState
    w.writeUInt(42); // 0 nesEL
    w.writeUInt(0); // 1 nesBprev
    w.writeUInt(0); // 2 nesBcur
    w.writeArrayHeader(3); // 3 nesEs = EpochState = [AccountState, LedgerState, Snapshots]
    w.writeNull(); // AccountState
    w.writeNull(); // LedgerState
    w.writeArrayHeader(4); // Snapshots = [mark, set, go, fee]
    w.writeNull(); // mark
    w.writeArrayHeader(2); // set = SetSnapShot = [SnapShot, leiosCommittee]
    w.writeArrayHeader(2); // SnapShot = [stakeAndDelegation, poolParams]
    w.writeMapHeader(1); // {credential => [coin, poolId]}
    w.writeArrayHeader(2).writeUInt(0).writeBytes(CRED);
    w.writeArrayHeader(2).writeUInt(STAKE).writeBytes(POOL);
    w.writeMapHeader(1); // {poolId => PoolParams row}
    w.writeBytes(POOL);
    // Short row (5 fields): stake, relative stake, owners, other stake, vrf key hash.
    // Below POOL_ROW_REWARD_FIELDS, so the row contributes its frozen VRF key and no params.
    w.writeArrayHeader(5);
    w.writeUInt(0);
    w.writeUInt(0);
    w.writeArrayHeader(0); // owners: none
    w.writeUInt(0);
    w.writeBytes(VRF);
    w.writeMapHeader(0); // leiosCommittee (never read by loadStakeSnapshot)
    w.writeNull(); // go (unread: only snapshot index 1 is entered)
    w.writeNull(); // fee (unread)
    w.writeUInt(0); // 4 nesRu
    w.writeNull(); // 5 stashedAVVMAddresses = () — the pinned-ledger null, not a PoolDistr

    return w.toByteArray();
  }

  private static byte[] fill(byte v, int n) {
    byte[] b = new byte[n];
    Arrays.fill(b, v);
    return b;
  }
}
