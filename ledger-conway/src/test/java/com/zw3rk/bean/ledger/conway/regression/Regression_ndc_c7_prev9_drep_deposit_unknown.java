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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import java.util.Arrays;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * NDC-C7: a pre-v9 checkpoint's {@code DRepState} has no deposit field (only {@code drepExpiry} and
 * {@code drepAnchor}). The DRep is still registered: the seed records {@link
 * CertState#DEPOSIT_UNKNOWN} so {@link CertState#isDRepRegistered} holds while {@link
 * CertState#drepDeposit} stays empty (fall back to the parameter bound, never reject).
 */
final class Regression_ndc_c7_prev9_drep_deposit_unknown {

  private static final long DREP_DEPOSIT = 500_000_000L;

  private static Credential cred(int b) {
    return Credential.keyHash(filled(28, b));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
  }

  @Test
  void shortDRepStateSeedsDepositUnknown() {
    Credential prev9 = cred(0x61);
    Credential current = cred(0x62);
    // VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]
    CborWriter w = new CborWriter().writeArrayHeader(3).writeMapHeader(2);
    writeCredential(w, prev9);
    w.writeArrayHeader(2).writeUInt(120).writeNull(); // pre-v9: [drepExpiry, drepAnchor]
    writeCredential(w, current);
    w.writeArrayHeader(4)
        .writeUInt(130)
        .writeNull()
        .writeUInt(DREP_DEPOSIT)
        .writeArrayHeader(0); // full DRepState
    w.writeArrayHeader(0).writeUInt(0); // committee state + dormant epochs (not read)

    Map<Credential, Long> deposits = SnapshotGovStateLoader.decodeDRepDeposits(w.toByteArray());
    assertEquals(Map.of(prev9, CertState.DEPOSIT_UNKNOWN, current, DREP_DEPOSIT), deposits);

    CertState state = new CertState(Map.of(), Map.of(), Map.of(), deposits, Map.of());
    assertTrue(state.isDRepRegistered(prev9), "a pre-v9 DRep is still registered");
    assertEquals(
        OptionalLong.empty(), state.drepDeposit(prev9), "with no recorded amount to refund");
    assertTrue(state.isDRepRegistered(current));
    assertEquals(OptionalLong.of(DREP_DEPOSIT), state.drepDeposit(current));
  }

  @Test
  void seededLedgerStateKeepsPrev9DRepRegistered() {
    Credential prev9 = cred(0x63);
    LedgerState s = new LedgerState();
    s.seedDRepDeposits(Map.of(prev9, CertState.DEPOSIT_UNKNOWN));
    assertTrue(
        s.drepDeposits().containsKey(prev9), "the unknown-deposit record still names the DRep");
  }
}
