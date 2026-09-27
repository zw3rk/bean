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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * <b>L-REFUND-DREPSEED</b> — the production validation projection ({@code
 * LedgerStateTracker.certStateForValidation}, wired into both the mempool and {@code
 * BlockValidator}) carries each requested DRep's recorded deposit, and the targeted request names
 * the DRep credentials of a transaction's DRep certificates.
 *
 * <p>Before the fix the projection passed an empty DRep map and {@link
 * CertStateSource#credentialsFor} requested only stake credentials, so no cross-block {@code
 * unreg_drep_cert} could ever meet upstream's exact refund equality.
 */
final class Regression_lrefund_drepseed_projection_carries_drep_deposit {

  private static final long DREP_DEPOSIT = 500_000_000L;

  /** (−) A folded tag-16 registration reaches the tracker's validation projection. */
  @Test
  void theTrackerProjectionCarriesTheRecordedDRepDeposit() {
    Credential drep = Credential.keyHash(filled(28, 0x41));
    Credential never = Credential.keyHash(filled(28, 0x42));
    LedgerState state = new LedgerState();
    state.applyStakeCerts(StakeDelegationCerts.fromTxBody(regDRepBody(drep)));

    LedgerStateTracker tracker =
        new LedgerStateTracker(state, EpochSchedule.forNetwork("preview"));
    CertState projection = tracker.certStateForValidation(List.of(drep, never), List.of());

    assertEquals(OptionalLong.of(DREP_DEPOSIT), projection.drepDeposit(drep));
    assertEquals(
        OptionalLong.empty(),
        projection.drepDeposit(never),
        "an unknown DRep stays absent — the refund rule falls back to the bound");
  }

  /** (−) The targeted request names the DRep of a tag-16/17 certificate. */
  @Test
  void theTargetedRequestNamesDRepCredentials() {
    Credential registering = Credential.keyHash(filled(28, 0x43));
    Credential leaving = Credential.keyHash(filled(28, 0x44));
    Transaction tx =
        new Transaction(
            filled(32, 0x45),
            List.of(),
            List.of(),
            0,
            0,
            0,
            new Certificates(
                0,
                0,
                false,
                DREP_DEPOSIT,
                DREP_DEPOSIT,
                List.of(
                    new Cert.RegDRep(registering, DREP_DEPOSIT),
                    new Cert.UnRegDRep(leaving, DREP_DEPOSIT))));
    var requested = CertStateSource.credentialsFor(List.of(tx));
    assertTrue(requested.contains(registering), "reg_drep credential requested");
    assertTrue(requested.contains(leaving), "unreg_drep credential requested");
  }

  /** {@code {4: [[16, [0, h], coin, null]]}}. */
  private static byte[] regDRepBody(Credential drep) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(4).writeUInt(16);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(drep.hash());
    w.writeUInt(DREP_DEPOSIT).writeNull();
    return w.toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
