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
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * ZD131: a committee member's term is an {@code EpochNo} (Word64). Upstream keeps a member active
 * while {@code currentEpoch <= validUntil} on that Word64 ({@code cardano-ledger 9df9f98c},
 * {@code Conway/Governance/Internal.hs:478-481}; {@code Conway/Rules/Ratify.hs:151}). The loader
 * read the term into a signed long, so a term at or above 2^63 compared below every epoch and the
 * member was deactivated.
 */
final class Regression_zd131_committee_term_is_unsigned {

  private static final Credential MEMBER = Credential.keyHash(filled(28, 0xB1));
  private static final Credential HOT = Credential.keyHash(filled(28, 0xB2));

  /** Whether the sole member (hot key authorized) is active entering epoch 10 (ratify epoch 9). */
  private static boolean active(long term) {
    SnapshotGovState seed =
        new SnapshotGovState(
            GovState.EMPTY,
            new LinkedHashMap<>(Map.of(MEMBER, term)),
            Ratio.of(1, 2),
            Map.of(),
            List.of(),
            new DRepStakeDistribution(Map.of()),
            Map.of(),
            new LinkedHashMap<>(),
            true);
    GovernanceEnactment.Inputs inputs =
        SnapshotGovStateLoader.buildInputs(seed, Map.of(MEMBER, Optional.of(HOT)), 10, 0, 0);
    assertEquals(1, inputs.committee().members().size());
    return inputs.committee().members().get(0).active();
  }

  @Test
  void aTermAtOrAbove2Pow63IsNeverExpired() {
    assertTrue(active(Long.MIN_VALUE), "term 2^63 (reads negative) is active");
    assertTrue(active(-1L), "term 2^64-1 (reads negative) is active");
  }

  @Test
  void ordinaryTermsStillExpireOnTheirEpoch() {
    assertTrue(active(9), "ratify epoch 9 <= term 9");
    assertTrue(active(1_000));
    assertFalse(active(8), "ratify epoch 9 > term 8: expired");
    assertFalse(active(0));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
