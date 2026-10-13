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

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A snapshot whose total active stake is zero is emitted with total (and denominator) 1, as the
 * ledger does: {@code sumAllActiveStake} "defaulting to 1 lovelace if empty" returns a {@code
 * NonZero Coin} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/State/Stake.hs:156-159}, same
 * in the pin a8202cd7f3 and in cardano-ledger-conway-1.22.1.0), used as {@code ssTotalActiveStake}
 * ({@code State/SnapShots.hs:298-301, 424}) and as the denominator of {@code spssStakeRatio}
 * ({@code SnapShots.hs:207}).
 */
final class StakeSnapshotsZeroTotalTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  @Test
  void zeroTotalActiveStakeDefaultsToOne() {
    byte[] pool = filled(28, 0xAA);
    Credential c = Credential.keyHash(filled(28, 0x11));
    StakeSnapshot snap = new StakeSnapshot(Map.of(c, 0L), Map.of(c, pool));

    PoolDistribution pd =
        StakeSnapshots.distributionOf(snap, Map.of(hex(pool), filled(32, 0x01)));

    assertEquals(1L, pd.totalActiveStake());
    assertEquals(1, pd.pools().size());
    assertEquals(0L, pd.pools().get(0).stakeNumerator());
    assertEquals(1L, pd.pools().get(0).stakeDenominator());
  }

  @Test
  void nonZeroTotalIsUnchanged() {
    byte[] pool = filled(28, 0xAA);
    Credential c = Credential.keyHash(filled(28, 0x11));
    StakeSnapshot snap = new StakeSnapshot(Map.of(c, 7L), Map.of(c, pool));

    PoolDistribution pd =
        StakeSnapshots.distributionOf(snap, Map.of(hex(pool), filled(32, 0x01)));

    assertEquals(7L, pd.totalActiveStake());
    assertEquals(7L, pd.pools().get(0).stakeDenominator());
  }
}
