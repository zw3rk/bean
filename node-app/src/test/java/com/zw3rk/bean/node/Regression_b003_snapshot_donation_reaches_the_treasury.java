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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A ledger snapshot taken inside an epoch holds the treasury donations made since the last boundary
 * in {@code utxosDonation}; the next boundary moves them into the treasury (cardano-ledger {@code
 * a8202cd7f3} {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:354}, {@code :359}).
 * The donating transactions are in blocks before the snapshot point, which a node booted from the
 * snapshot does not fold, so the amount must be seeded: mainnet's epoch-643 snapshot holds
 * 3,141,592 lovelace there, and a node booted from it kept its treasury that much below the chain's
 * from the boundary into 644 on.
 */
final class Regression_b003_snapshot_donation_reaches_the_treasury {

  private static final long EPOCH = 86_400L;
  private static final long TREASURY = 1_000_000_000_000L;
  private static final long DONATION = 3_141_592L;

  /** A ledger-state snapshot reduced to the path to {@code UTxOState} and its six fields. */
  private static byte[] snapshot(long donation) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1); // [snapshotVersion, [ledgerState, headerState]]
    w.writeArrayHeader(2);
    w.writeArrayHeader(1); // the telescope: the current era alone
    w.writeArrayHeader(2).writeArrayHeader(0); // [bound, versionedState]
    w.writeArrayHeader(2).writeUInt(2); // [2, shelleyLedgerState]
    w.writeArrayHeader(2).writeArrayHeader(0); // [tip, NewEpochState]
    w.writeArrayHeader(4).writeUInt(0).writeMapHeader(0).writeMapHeader(0); // nesEL, blocks
    w.writeArrayHeader(2).writeArrayHeader(0); // EpochState = [accountState, LedgerState]
    w.writeArrayHeader(2).writeArrayHeader(0); // LedgerState = [certState, UTxOState]
    w.writeArrayHeader(6).writeMapHeader(0).writeUInt(0).writeUInt(0); // utxo, deposited, fees
    w.writeArrayHeader(0).writeArrayHeader(0).writeUInt(donation); // govState, stake, donation
    return w.writeArrayHeader(0).toByteArray(); // headerState
  }

  /** σ as a snapshot boot leaves it in epoch 0: seeded snapshots and pots, nothing folded. */
  private static LedgerStateTracker sigma() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedPots(new Pots(TREASURY, 0L, 0L));
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  private static long treasuryAfterTheNextBoundary(LedgerStateTracker sigma) {
    sigma.applyBlock(
        new LedgerPoint(EPOCH + 5, Ws39SettledFixtures.hashFor(1)),
        Ws58ChainFixtures.block(new byte[0][]));
    return sigma.ledgerState().pots().orElseThrow().treasury();
  }

  @Test
  void theSnapshotsPendingDonationIsInTheTreasuryAfterTheNextBoundary() {
    LedgerStateTracker sigma = sigma();
    FullNodeMain.seedSnapshotDonation(sigma, snapshot(DONATION), false);
    assertEquals(DONATION, sigma.ledgerState().pendingTreasuryDonation());
    assertEquals(
        TREASURY + DONATION,
        treasuryAfterTheNextBoundary(sigma),
        "EPOCH adds utxosDonation to the treasury (Epoch.hs:354) and clears it (:359)");
    assertEquals(0L, sigma.ledgerState().pendingTreasuryDonation());
  }

  /** The valid neighbour: a snapshot with nothing pending leaves the treasury as it was. */
  @Test
  void aSnapshotWithNothingPendingLeavesTheTreasuryAlone() {
    LedgerStateTracker sigma = sigma();
    FullNodeMain.seedSnapshotDonation(sigma, snapshot(0L), false);
    assertEquals(TREASURY, treasuryAfterTheNextBoundary(sigma));
  }

  /** A state restored from a checkpoint holds its own pending total: the snapshot's is not used. */
  @Test
  void aCheckpointResumeIsNotSeededFromTheSnapshot() {
    LedgerStateTracker sigma = sigma();
    FullNodeMain.seedSnapshotDonation(sigma, snapshot(DONATION), true);
    assertEquals(0L, sigma.ledgerState().pendingTreasuryDonation());
  }

  /** A snapshot that does not decode there must not stop the boot. */
  @Test
  void anUnreadableSnapshotLeavesThePotUnseededAndDoesNotThrow() {
    LedgerStateTracker sigma = sigma();
    assertDoesNotThrow(
        () -> FullNodeMain.seedSnapshotDonation(sigma, new byte[] {(byte) 0x80}, false));
    assertEquals(0L, sigma.ledgerState().pendingTreasuryDonation());
    assertDoesNotThrow(() -> FullNodeMain.seedSnapshotDonation(null, snapshot(DONATION), false));
  }
}
