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
import java.util.HexFormat;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * ouroboros-leios#1010 / cardano-ledger#5988 forward compatibility: {@code IndividualPoolStake}
 * grows a 4th CBOR field.
 *
 * <p>cardano-ledger's Leios work adds {@code individualPoolStakeBls :: StrictMaybe LeiosKey} to
 * {@code IndividualPoolStake}; its encoder switches from {@code encodeListLen 3} to {@code
 * encodeListLen 4} unconditionally (the decoder accepts either). {@code
 * SnapshotLoader#readPoolStake} previously read the array header, discarded it, consumed three
 * fields positionally and returned — leaving the 4th item on the stream. Because {@code nesPd} is a
 * <em>map</em> of {@code poolId => IndividualPoolStake}, that residue desynchronises the very next
 * entry and corrupts the whole pool distribution: σ's denominator, silently.
 *
 * <p>The fix reads the declared length and drains whatever is not modelled — the same idiom {@code
 * readPoolParams} already uses for its optional tail.
 *
 * <p>Both cases below decode a <b>two-entry</b> map precisely because a single-entry map would pass
 * even while broken (the residue would only be noticed by the trailing {@code totalActiveStake}).
 * The second pool and the total are the real assertions.
 */
final class Regression_1010_pool_stake_trailing_field_drain {

  private static final byte[] POOL_A = fill((byte) 0xA1, 28);
  private static final byte[] POOL_B = fill((byte) 0xB2, 28);
  private static final byte[] VRF_A = fill((byte) 0x1A, 32);
  private static final byte[] VRF_B = fill((byte) 0x2B, 32);
  private static final long TOTAL_ACTIVE_STAKE = 21_428_560_878_223_742L;

  private static byte[] fill(byte v, int n) {
    byte[] b = new byte[n];
    java.util.Arrays.fill(b, v);
    return b;
  }

  /**
   * A minimal snapshot {@code state} whose {@code nesPd} holds two pools. {@code fields} is the
   * declared {@code IndividualPoolStake} array length: 3 = today's encoding, 4 = the Leios one (a
   * trailing {@code StrictMaybe LeiosKey}, encoded here as the {@code SNothing} the ledger writes
   * for a pool that has not registered a key).
   */
  private static byte[] stateWithPoolDistr(int fields) {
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

    w.writeArrayHeader(6); // NewEpochState: nesPd is index 5
    w.writeUInt(647); // 0 nesEL
    w.writeUInt(0); // 1 nesBprev
    w.writeUInt(0); // 2 nesBcur
    w.writeUInt(0); // 3 nesEs
    w.writeUInt(0); // 4 nesRu

    w.writeArrayHeader(2); // 5 nesPd = PoolDistr = [poolMap, totalActiveStake]
    w.writeMapHeader(2);
    writePoolStake(w, POOL_A, VRF_A, 2_551_034_359L, 1_000_000_000_000L, 54_629_264_107_418L, fields);
    writePoolStake(w, POOL_B, VRF_B, 8_558L, 100_000_000L, 1_834_870_051_446L, fields);
    w.writeUInt(TOTAL_ACTIVE_STAKE);

    return w.toByteArray();
  }

  private static void writePoolStake(
      CborWriter w, byte[] poolId, byte[] vrf, long num, long den, long totalStake, int fields) {
    w.writeBytes(poolId);
    w.writeArrayHeader(fields); // IndividualPoolStake
    w.writeTag(30); // Rational
    w.writeArrayHeader(2);
    w.writeUInt(num);
    w.writeUInt(den);
    w.writeUInt(totalStake);
    w.writeBytes(vrf);
    for (int i = 3; i < fields; i++) {
      w.writeNull(); // individualPoolStakeBls = SNothing (and any further unknown tail)
    }
  }

  private static void assertDecodesBothPools(PoolDistribution pd) {
    assertEquals(2, pd.pools().size(), "both map entries must decode");
    assertEquals(
        TOTAL_ACTIVE_STAKE,
        pd.totalActiveStake(),
        "the trailing totalActiveStake must still land — it is σ's denominator");

    PoolDistribution.PoolStake a = pd.pools().get(0);
    PoolDistribution.PoolStake b = pd.pools().get(1);
    HexFormat hex = HexFormat.of();
    assertEquals(hex.formatHex(POOL_A), hex.formatHex(a.poolId()), "first pool id");
    assertEquals(hex.formatHex(VRF_A), hex.formatHex(a.vrfKeyHash()), "first pool vrf");
    assertEquals(54_629_264_107_418L, a.totalStake(), "first pool stake");
    assertEquals(
        hex.formatHex(POOL_B),
        hex.formatHex(b.poolId()),
        "SECOND pool id — this is what desyncs when the 4th field is left on the stream");
    assertEquals(hex.formatHex(VRF_B), hex.formatHex(b.vrfKeyHash()), "second pool vrf");
    assertEquals(1_834_870_051_446L, b.totalStake(), "second pool stake");
  }

  @Test
  @DisplayName("(+) today's 3-field IndividualPoolStake decodes unchanged")
  void threeFieldEncodingStillDecodes() {
    assertDecodesBothPools(SnapshotLoader.loadPoolDistr(stateWithPoolDistr(3)));
  }

  @Test
  @DisplayName("(−) a 4-field IndividualPoolStake (Leios BLS key) no longer desyncs the map")
  void fourFieldEncodingDrainsTheTrailingField() {
    assertDecodesBothPools(SnapshotLoader.loadPoolDistr(stateWithPoolDistr(4)));
  }

  @Test
  @DisplayName("a future 5-field encoding degrades gracefully rather than corrupting")
  void unknownFurtherFieldsAreAlsoDrained() {
    assertDecodesBothPools(SnapshotLoader.loadPoolDistr(stateWithPoolDistr(5)));
  }
}
