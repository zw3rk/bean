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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Regression (L-REFUND): the validation {@link CertState} projection must carry each registered
 * credential's <b>recorded deposit</b>, not a {@code 0L} membership marker.
 *
 * <p>This is the seam that decides which tier of the deregistration-refund rule fires. {@code
 * LedgerValidator.requireCertificateDeposits} compares a cross-transaction {@code unreg_cert}
 * refund against the recorded deposit when the projection names it (upstream's {@code
 * checkInvalidRefund}, exact) and otherwise against the current {@code keyDeposit} parameter (the
 * L-REFUND bound, safe). {@code LedgerStateTracker.certStateForValidation} is what production wires
 * into both hot paths — {@code FullNodeMain} hands it to the mempool ({@code setCertStateSource})
 * and to {@code BlockValidator} ({@code setValidationCertStateSource}) — so if it flattens every
 * deposit to {@code 0L}, the exact tier can never fire and a governance decrease false-rejects
 * chain-valid deregistrations.
 *
 * <p>The amount is <em>already</em> in {@link LedgerState}: seeded for pre-snapshot credentials
 * from the bootstrap snapshot's {@code DState} accounts ({@code SnapshotLoader.loadAccountDeposits}
 * → {@code LedgerState.seedStakeDeposits}) and folded from every post-snapshot registration cert.
 * The projection was the only thing dropping it.
 *
 * <p>The counterpart matters just as much: a credential the projection knows is registered but
 * whose deposit it cannot name must come through as {@link CertState#DEPOSIT_UNKNOWN}, which reads
 * back as an <em>empty</em> deposit and degrades to the bound. Storing {@code 0L} there would read
 * as "deposited nothing" and reject every honest deregistration — the #156 wedge class, strictly
 * worse than the bound it replaces.
 */
final class Regression_l_refund_projection_carries_recorded_deposit {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  @Test
  void theValidationProjectionCarriesTheSnapshotSeededAndFoldedDeposits() {
    Credential preSnapshot = cred(0x71); // registered before the bootstrap point
    Credential folded = cred(0x72); // registered by a followed block
    Credential amountUnknown = cred(0x73); // registered, but no deposit recorded anywhere
    Credential absent = cred(0x74); // not registered at all

    LedgerState state = new LedgerState();
    // All three registered; only the first two have a deposit bean can name.
    state.seedDelegations(
        new HashMap<>(
            Map.of(
                preSnapshot, filled(28, 0x7A),
                folded, filled(28, 0x7A),
                amountUnknown, filled(28, 0x7A))));
    state.seedStakeDeposits(new HashMap<>(Map.of(preSnapshot, 4_000_000L)));
    state.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(folded),
            List.of(),
            List.of(),
            List.of(),
            new HashMap<>(Map.of(folded, 2_000_000L))));

    LedgerStateTracker tracker =
        new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"));
    CertState projection =
        tracker.certStateForValidation(
            List.of(preSnapshot, folded, amountUnknown, absent), List.of());

    assertEquals(
        4_000_000L,
        projection.stakeDeposit(preSnapshot).orElseThrow(),
        "the snapshot-seeded deposit must reach the validator, not a 0L membership marker");
    assertEquals(
        2_000_000L,
        projection.stakeDeposit(folded).orElseThrow(),
        "and so must a deposit folded from a followed registration cert");

    assertTrue(
        projection.isStakeRegistered(amountUnknown),
        "a registered credential stays registered even when its deposit is unknown");
    assertTrue(
        projection.stakeDeposit(amountUnknown).isEmpty(),
        "an unknown amount must read back EMPTY (fall back to the bound), never as the deposit 0");

    assertFalse(projection.isStakeRegistered(absent), "membership is unchanged by this fix");
    assertTrue(projection.stakeDeposit(absent).isEmpty());
  }
}
