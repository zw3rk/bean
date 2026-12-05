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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import org.junit.jupiter.api.Test;

/**
 * WB-11 / Fable-B1: a Conway-born major-8 chain folds DRep expiry from genesis under the enacted
 * major. Upstream pin {@code a8202cd7f3} ({@code GovCert.hs} {@code computeDRepExpiryVersioned}):
 * the bootstrap phase is {@code pvMajor == 9} ({@code Conway/Era.hs:257-258}); at major 8 a
 * registration deducts the dormant epochs ({@code (epoch + drepActivity) - dormant}), while at
 * major 9 it does not. The fold must route the same way, or a DRep's stake drops from the tally on
 * one side only and RATIFY enacts different parameters.
 */
final class BirthEraDRepTrackingTest {

  private static final long ACTIVITY = 10L;
  private static final long REG_EPOCH = 3L;

  private static GovernanceTracker trackedTracker(int major, long activity) {
    GovernanceTracker tracker =
        new GovernanceTracker(
            GovState.EMPTY.withDRepActivity(DRepActivity.EMPTY),
            VoteDelegationState.EMPTY,
            slot -> 0L,
            () -> -1L);
    tracker.seedProtocolMajor(major);
    tracker.setDRepActivity(() -> activity);
    return tracker;
  }

  @Test
  void conwayBornMajor8DeductsDormantEpochs() {
    GovernanceTracker tracker = trackedTracker(8, ACTIVITY);
    Credential first = Credential.keyHash(filled(0x21));
    Credential second = Credential.keyHash(filled(0x22));

    // Registered before any dormant epoch: no deduction.
    tracker.applyTxBody(regBody(first), REG_EPOCH);
    assertEquals(
        REG_EPOCH + ACTIVITY,
        tracker.govState().drepActivity().expiryOf(first).orElseThrow(),
        "registration with no dormant epochs expires at epoch + drepActivity");

    // Two dormant boundaries, then a registration mid-dormancy: upstream deducts the counter.
    tracker.countDormantEpoch();
    tracker.countDormantEpoch();
    tracker.applyTxBody(regBody(second), REG_EPOCH + 2);
    assertEquals(
        REG_EPOCH + ACTIVITY,
        tracker.govState().drepActivity().expiryOf(second).orElseThrow(),
        "major 8 deducts the dormant epochs: (5 + 10) - 2");
  }

  @Test
  void bootstrapMajorNineIgnoresDormantEpochs() {
    GovernanceTracker tracker = trackedTracker(9, ACTIVITY);
    Credential drep = Credential.keyHash(filled(0x21));

    tracker.countDormantEpoch();
    tracker.countDormantEpoch();
    tracker.applyTxBody(regBody(drep), REG_EPOCH + 2);
    assertEquals(
        REG_EPOCH + 2 + ACTIVITY,
        tracker.govState().drepActivity().expiryOf(drep).orElseThrow(),
        "bootstrap (major 9) ignores the dormant counter");
  }

  @Test
  void untrackedStateFoldsNoExpiry() {
    GovernanceTracker tracker = new GovernanceTracker();
    tracker.seedProtocolMajor(8);
    tracker.setDRepActivity(() -> ACTIVITY);
    Credential drep = Credential.keyHash(filled(0x21));

    tracker.applyTxBody(regBody(drep), REG_EPOCH);
    assertFalse(
        tracker.govState().drepActivity().tracked(),
        "without a tracked seed (no birth era, major 8) nothing is tracked");
  }

  private static byte[] regBody(Credential drep) {
    return regBody(drep.hash());
  }

  private static byte[] regBody(byte[] drep) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(drep)
        .writeUInt(500_000_000L)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }
}
