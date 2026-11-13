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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * ZD131 sibling: a DRep's expiry is an {@code EpochNo} (Word64) and RATIFY leaves it out of the
 * ratio only when {@code reCurrentEpoch > drepExpiry} on that Word64 (cardano-ledger {@code
 * Conway/Rules/Ratify.hs:264-267}). The loader compared the expiry as a signed long, so an expiry
 * at or above 2^63 (a negative long) read as expired at every epoch.
 */
final class Regression_zd131_drep_expiry_is_unsigned {

  private static final Credential DREP = Credential.keyHash(filled(28, 0xC1));
  private static final Credential UNKNOWN = Credential.keyHash(filled(28, 0xC2));

  /** Whether {@code DREP} (expiry {@code expiry}) is expired entering {@code enteringEpoch}. */
  private static boolean expired(long expiry, long enteringEpoch, Credential who) {
    SnapshotGovState seed =
        new SnapshotGovState(
            GovState.EMPTY,
            new LinkedHashMap<>(),
            Ratio.of(1, 2),
            Map.of(),
            List.of(),
            new DRepStakeDistribution(Map.of()),
            new LinkedHashMap<>(Map.of(DREP, expiry)),
            new LinkedHashMap<>(),
            false);
    GovernanceEnactment.Inputs inputs =
        SnapshotGovStateLoader.buildInputs(seed, Map.of(), enteringEpoch, 0, 0);
    return inputs.dRepExpired().test(who);
  }

  @Test
  void anExpiryAtOrAbove2Pow63IsNotExpiredBeforeItsEpoch() {
    // ratify epoch 9 (entering 10) against expiry 2^63 and 2^64-1: both are far in the future.
    assertFalse(expired(Long.MIN_VALUE, 10, DREP));
    assertFalse(expired(-1L, 10, DREP));
  }

  @Test
  void theCompareStaysUnsignedAcrossTheBoundary() {
    // entering epoch 0 has no completed epoch: no registered DRep is expired, whatever its expiry
    // (the wrapped ratify epoch 2^64-1 must not read as past every expiry).
    assertFalse(expired(Long.MIN_VALUE, 0, DREP));
    assertFalse(expired(-1L, 0, DREP));
    assertFalse(expired(0, 0, DREP));
    // ...an unregistered DRep is still left out of the ratio.
    assertTrue(expired(0, 0, UNKNOWN));
  }

  @Test
  void ordinaryExpiriesAndUnregisteredDRepsAreUnchanged() {
    assertFalse(expired(9, 10, DREP), "ratify epoch 9 > expiry 9 is false");
    assertTrue(expired(8, 10, DREP), "ratify epoch 9 > expiry 8");
    assertTrue(expired(1_000, 10, UNKNOWN) , "no recorded expiry: not registered, left out");
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
