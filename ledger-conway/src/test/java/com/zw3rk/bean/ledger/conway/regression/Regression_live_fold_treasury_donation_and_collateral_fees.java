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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (A-MED-17): the two pot movements the live follow fold used to drop, each of which
 * {@code api/LedgerAccountingProvider} already got right.
 *
 * <p>(a) A transaction's {@code treasury_donation} (tx body key 22). cardano-ledger's Conway UTXO
 * rule accrues a valid transaction's donation into {@code UTxOState.utxosDonation} ({@code
 * updateTreasuryDonation}) and the EPOCH rule moves the accumulated total into the treasury and
 * clears it ({@code casTreasuryL <>~ utxosDonationL}; {@code utxosDonationL .~ zero}). The fold
 * ignored the field, so the live treasury drifted permanently low by Σ donations — while {@code
 * requireValueConservation} still charged the donation on the produced side.
 *
 * <p>(b) A phase-2-invalid transaction's forfeited collateral. The UTXOS rule adds {@code
 * collAdaBalance} to {@code utxosFees} on the {@code IsValid False} arm ({@code
 * Babbage/Rules/Utxo.hs}, "NEW to Babbage"), and the next boundary folds the fees pot into the
 * reward pot. The fold moved the collateral through the UTxO/σ half only, so the reward pot was
 * under-funded by the collateral of every phase-2-failed transaction and <b>every pool was
 * under-paid</b>.
 *
 * <p>Both fixes are journaled, so the third test pins that a reorg reverses them.
 */
final class Regression_live_fold_treasury_donation_and_collateral_fees {

  private static final StakeSnapshot EMPTY_SNAPSHOT = new StakeSnapshot(Map.of(), Map.of());

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A body {@code {0: [], 1: [], 2: fee, 22: donation}} — the Conway treasury-donation field. */
  private static Transaction donationTx(long fee, long donation) {
    return ConwayTx.decodeBody(
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1)
            .writeArrayHeader(0) // outputs
            .writeUInt(2)
            .writeUInt(fee)
            .writeUInt(22)
            .writeUInt(donation) // treasury_donation
            .toByteArray());
  }

  /**
   * A body {@code {0: [], 1: [], 2: fee, 13: [collateral input], 16: collateral return, 17: total}}
   * — the shape a phase-2-invalid transaction forfeits its collateral through.
   */
  private static Transaction invalidCollateralTx(long totalCollateral) {
    return ConwayTx.decodeBody(
        new CborWriter()
            .writeMapHeader(6)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1)
            .writeArrayHeader(0) // outputs
            .writeUInt(2)
            .writeUInt(170_000) // fee (NOT collected for a phase-2-invalid tx)
            .writeUInt(13) // collateral inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x0C))
            .writeUInt(0)
            .writeUInt(16) // collateral return
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(17) // total_collateral == Σ collateral inputs − the return (feesOK part 6)
            .writeUInt(totalCollateral)
            .toByteArray());
  }

  private static LedgerState seeded(Pots pots) {
    LedgerState s = new LedgerState();
    s.seedPots(pots);
    s.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);
    return s;
  }

  @Test
  void aDonationReachesTheTreasuryAtTheEpochBoundary() {
    LedgerState s = seeded(new Pots(100L, 1_000L, 50L));

    Transaction donation = donationTx(170_000L, 7_000_000L);
    s.applyTransaction(donation);
    s.accrueTreasuryDonation(donation);
    assertEquals(
        new Pots(100L, 1_000L, 50L),
        s.pots().orElseThrow(),
        "upstream holds the donation in utxosDonation until EPOCH — the pots do not move yet");

    s.tickEpoch();
    assertEquals(
        new Pots(7_000_100L, 1_000L, 50L),
        s.pots().orElseThrow(),
        "the boundary moves the accrued donation into the treasury and clears the pending total");

    s.tickEpoch();
    assertEquals(
        new Pots(7_000_100L, 1_000L, 50L),
        s.pots().orElseThrow(),
        "the pending total was cleared, so a second boundary must not credit it twice");
  }

  @Test
  void forfeitedCollateralAccruesIntoTheFeesPot() {
    LedgerState s = seeded(new Pots(100L, 1_000L, 50L));
    Transaction tx = invalidCollateralTx(4_500_000L);

    s.applyInvalidTransactionCollateral(tx);
    s.accrueCollateralFees(tx);

    assertEquals(
        new Pots(100L, 1_000L, 4_500_050L),
        s.pots().orElseThrow(),
        "the forfeited collateral is fee income (UTXOS: utxosFees <> collAdaBalance)");
  }

  @Test
  void aReorgReversesBothPotMovements() {
    LedgerState s = seeded(new Pots(100L, 1_000L, 50L));
    s.enableJournal(10);
    LedgerPoint parent = new LedgerPoint(10L, filled(32, 0x01));
    s.beginBlock(parent);
    s.commitBlock();

    LedgerPoint child = new LedgerPoint(20L, filled(32, 0x02));
    s.beginBlock(child);
    Transaction invalid = invalidCollateralTx(4_500_000L);
    s.applyInvalidTransactionCollateral(invalid);
    s.accrueCollateralFees(invalid);
    Transaction donation = donationTx(170_000L, 7_000_000L);
    s.applyTransaction(donation);
    s.accrueTreasuryDonation(donation);
    s.tickEpoch(); // moves the donation into the treasury inside this block's frame
    s.commitBlock();
    assertEquals(new Pots(7_000_100L, 1_000L, 4_500_050L), s.pots().orElseThrow());

    s.rollbackTo(parent);
    assertEquals(
        new Pots(100L, 1_000L, 50L),
        s.pots().orElseThrow(),
        "both the collateral fee and the donation transfer record their inverse");

    // And the pending donation itself was rewound, so re-crossing a boundary credits nothing.
    s.tickEpoch();
    assertEquals(new Pots(100L, 1_000L, 50L), s.pots().orElseThrow());
  }
}
