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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import java.util.Arrays;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * What a node booted from a ledger snapshot must take from it for RATIFY and the treasury to follow
 * the chain (remediation batch b003), on hand-built snapshot fragments:
 *
 * <ul>
 *   <li>the LIVE DRep expiries and the dormant-epoch counter of the {@code VState} ({@code vsDReps}
 *       and {@code vsNumDormantEpochs}), which the governance fold continues from; RATIFY reads
 *       them through the DRep pulser (cardano-ledger {@code a8202cd7f3} {@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/Governance.hs:504}, {@code
 *       Rules/Ratify.hs:267});
 *   <li>{@code utxosDonation}, the donations since the last boundary, which EPOCH moves into the
 *       treasury at the next one ({@code Rules/Epoch.hs:354}, {@code :359}; the field is the last
 *       of {@code UTxOState}, {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/
 *       Types.hs:253-266}).
 * </ul>
 */
final class Regression_b003_snapshot_seeds_drep_expiry_and_donation {

  private static byte[] hash(int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return h;
  }

  private static CborWriter credential(CborWriter w, boolean script, int b) {
    return w.writeArrayHeader(2).writeUInt(script ? 1 : 0).writeBytes(hash(b));
  }

  /** {@code DRepState = [drepExpiry, drepAnchor, drepDeposit, drepDelegs]}. */
  private static CborWriter dRepState(CborWriter w, long expiry) {
    return w.writeArrayHeader(4)
        .writeUInt(expiry)
        .writeArrayHeader(0) // no anchor
        .writeUInt(500_000_000L)
        .writeArrayHeader(0); // no delegators
  }

  /** {@code VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]} with two DReps. */
  private static byte[] vState(long dormant) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeMapHeader(2);
    dRepState(credential(w, false, 0xA0), 650L);
    dRepState(credential(w, true, 0xB0), 12L);
    return w.writeMapHeader(0).writeUInt(dormant).toByteArray();
  }

  @Test
  void theLiveExpiriesAndTheDormantCounterAreRead() {
    DRepActivity activity = SnapshotGovStateLoader.decodeDRepActivity(vState(3));
    assertTrue(activity.tracked());
    assertEquals(OptionalLong.of(650L), activity.expiryOf(Credential.keyHash(hash(0xA0))));
    assertEquals(OptionalLong.of(12L), activity.expiryOf(Credential.scriptHash(hash(0xB0))));
    assertEquals(3, activity.numDormantEpochs(), "vsNumDormantEpochs, VState index 2");
    assertTrue(
        activity.expiredAt(Credential.scriptHash(hash(0xB0)), 13),
        "a DRep the snapshot holds as expired is expired from the first tally on");
  }

  /** The valid neighbour: a snapshot with no dormant epoch seeds a zero counter. */
  @Test
  void aSnapshotWithoutDormantEpochsSeedsZero() {
    assertEquals(0, SnapshotGovStateLoader.decodeDRepActivity(vState(0)).numDormantEpochs());
  }

  @Test
  void aVStateOfAnotherShapeIsRefusedNotGuessed() {
    byte[] twoFields =
        new CborWriter().writeArrayHeader(2).writeMapHeader(0).writeMapHeader(0).toByteArray();
    assertThrows(
        RuntimeException.class, () -> SnapshotGovStateLoader.decodeDRepActivity(twoFields));
  }

  // ---- utxosDonation
  // -----------------------------------------------------------------------------

  /**
   * A ledger-state snapshot reduced to the path to {@code UTxOState}: the version, a two-era
   * telescope whose last arm is {@code [bound, [2, [tip, NewEpochState]]]}, {@code NewEpochState =
   * [nesEL, nesBprev, nesBcur, EpochState]}, {@code EpochState = [accountState, LedgerState]},
   * {@code LedgerState = [certState, UTxOState]}.
   */
  private static byte[] snapshotWithUtxoState(int fields, long donation) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1); // [snapshotVersion, [ledgerState, headerState]]
    w.writeArrayHeader(2);
    w.writeArrayHeader(2); // the telescope: one past era, then the current one
    w.writeArrayHeader(0); // the past era
    w.writeArrayHeader(2).writeArrayHeader(0); // current era = [bound, versionedState]
    w.writeArrayHeader(2).writeUInt(2); // versionedState = [2, shelleyLedgerState]
    w.writeArrayHeader(2).writeArrayHeader(0); // shelleyLedgerState = [tip, NewEpochState]
    w.writeArrayHeader(4).writeUInt(643).writeMapHeader(0).writeMapHeader(0); // nesEL, blocks
    w.writeArrayHeader(2).writeArrayHeader(0); // EpochState = [accountState, LedgerState]
    w.writeArrayHeader(2).writeArrayHeader(0); // LedgerState = [certState, UTxOState]
    w.writeArrayHeader(fields);
    w.writeMapHeader(0).writeUInt(7).writeUInt(8); // utxo, deposited, fees
    if (fields == 6) {
      w.writeArrayHeader(0).writeArrayHeader(0).writeUInt(donation); // govState, stake, donation
    } else {
      for (int i = 3; i < fields; i++) {
        w.writeArrayHeader(0);
      }
    }
    return w.writeArrayHeader(0).toByteArray(); // headerState
  }

  @Test
  void theSnapshotsPendingDonationIsReadAndSeeded() {
    long donation = SnapshotGovStateLoader.loadUtxosDonation(snapshotWithUtxoState(6, 3_141_592L));
    assertEquals(3_141_592L, donation, "the last field of UTxOState (Types.hs:266)");

    LedgerState ledger = new LedgerState();
    assertEquals(0L, ledger.pendingTreasuryDonation());
    ledger.seedPendingTreasuryDonation(donation);
    assertEquals(
        3_141_592L,
        ledger.pendingTreasuryDonation(),
        "the next boundary moves it into the treasury (Epoch.hs:354)");
  }

  /** The valid neighbour: a snapshot taken with no donation pending seeds nothing. */
  @Test
  void aSnapshotWithNoPendingDonationSeedsZero() {
    assertEquals(0L, SnapshotGovStateLoader.loadUtxosDonation(snapshotWithUtxoState(6, 0L)));
  }

  @Test
  void aUtxoStateOfAnotherShapeIsRefusedNotGuessed() {
    assertThrows(
        RuntimeException.class,
        () -> SnapshotGovStateLoader.loadUtxosDonation(snapshotWithUtxoState(5, 0L)));
    assertThrows(
        IllegalArgumentException.class, () -> new LedgerState().seedPendingTreasuryDonation(-1L));
  }
}
