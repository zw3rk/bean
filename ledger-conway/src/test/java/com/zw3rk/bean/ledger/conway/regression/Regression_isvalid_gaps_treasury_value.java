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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * <b>ISVALID-GAPS item 1</b>: {@code validateTreasuryValue} was not implemented. cardano-ledger
 * {@code a8202cd7f3}, {@code Conway/Rules/Ledger.hs:377-379} runs it on the Phase2Valid arm of
 * LEDGER, against {@code chainAccountState ^. casTreasuryL}:
 *
 * <pre>{@code
 * SJust submittedTreasuryValue ->
 *   failureUnless (submittedTreasuryValue == actualTreasuryValue) $ ConwayTreasuryValueMismatch ...
 * }</pre>
 *
 * Admission enforces it. The block path counts and logs a mismatch until real data shows it never
 * disagrees ({@link MonitoredRule#TREASURY_VALUE}), and rejects only when that rule is enforced.
 */
final class Regression_isvalid_gaps_treasury_value {

  private static final long TREASURY = 1_500_000_000_000_000L;
  private static final long EPOCH_LENGTH = 86_400;
  private static final long EPOCH = 500;
  private static final long SLOT = EPOCH * EPOCH_LENGTH + 17;

  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final long FUNDED = 10_000_000L;

  // ---- admission: enforced -------------------------------------------------------------------

  @Test
  void admissionRejectsADeclaredTreasuryThatIsNotTheLedgers() {
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> validator().applyTransaction(tx(TREASURY - 1, true), new WitnessSet(List.of())));
    assertEquals(
        new ConwayApplyTxErr.TreasuryValueMismatch(TREASURY, TREASURY - 1),
        rejected.structuredError().orElseThrow(),
        "Mismatch(supplied, expected) carried as (computed, provided)");
  }

  @Test
  void admissionAcceptsTheLedgersTreasuryAndAnUndeclaredOne() {
    assertDoesNotThrow(
        () -> validator().applyTransaction(tx(TREASURY, true), new WitnessSet(List.of())));
    assertDoesNotThrow(
        () -> validator().applyTransaction(tx(-1, true), new WitnessSet(List.of())),
        "SNothing -> pure ()");
  }

  @Test
  void anUnwiredTreasuryIsNotAMismatch() {
    LedgerValidator v = validator();
    v.setTreasury(null);
    assertDoesNotThrow(() -> v.applyTransaction(tx(TREASURY - 1, true), new WitnessSet(List.of())));
  }

  // ---- block path: counted, and rejected only when enforced -------------------------------------

  @Test
  void theBlockPathCountsAChainValidMismatchAndAppliesTheTx() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): TREASURY_VALUE now enforces by default
    // (MonitoredRule.DEFAULT_ENFORCED); this test's own intent is the count-only path, so it
    // selects that explicitly instead of relying on the old implicit default.
    LedgerValidator v = validator();
    v.setBlockEnforce(MonitoredRule.TREASURY_VALUE, false);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx(TREASURY - 1, true), SLOT));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.TREASURY_VALUE));
    assertEquals(false, v.contains(SPENT), "the chain-valid tx applied: its input is spent");
  }

  @Test
  void theBlockPathRejectsAChainValidMismatchWhenEnforced() {
    LedgerValidator v = validator();
    v.setBlockEnforce(MonitoredRule.TREASURY_VALUE, true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(blockTx(TREASURY - 1, true), SLOT));
    assertEquals(
        new ConwayApplyTxErr.TreasuryValueMismatch(TREASURY, TREASURY - 1),
        rejected.structuredError().orElseThrow());
  }

  @Test
  void theBlockPathDoesNotCountTheLedgersTreasury() {
    LedgerValidator v = validator();
    v.setBlockEnforce(MonitoredRule.TREASURY_VALUE, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx(TREASURY, true), SLOT));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.TREASURY_VALUE));
  }

  @Test
  void aChainInvalidTxIsNotJudged() {
    LedgerValidator v = validator();
    v.setBlockEnforce(MonitoredRule.TREASURY_VALUE, true);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(blockTx(TREASURY - 1, false), SLOT),
        "upstream runs validateTreasuryValue on the Phase2Valid arm only");
  }

  @Test
  void aBlockInAnEpochTheViewDoesNotHoldIsNotJudged() {
    LedgerValidator v = validator();
    v.setBlockEnforce(MonitoredRule.TREASURY_VALUE, true);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(blockTx(TREASURY - 1, true), SLOT + EPOCH_LENGTH),
        "the first block of an epoch is validated before bean's state crosses the boundary");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** A treasury view that holds {@link #TREASURY} for {@link #EPOCH} (and for "current"). */
  private static OptionalLong treasuryInEpoch(long epoch) {
    return epoch < 0 || epoch == EPOCH ? OptionalLong.of(TREASURY) : OptionalLong.empty();
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator v = new LedgerValidator(utxo);
    v.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    v.setTreasury(Regression_isvalid_gaps_treasury_value::treasuryInEpoch);
    return v;
  }

  private static Transaction tx(long declaredTreasury, boolean valid) {
    return new Transaction(
        filled(32, valid ? 0x5A : 0x5B),
        List.of(SPENT),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(FUNDED))),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(COLLATERAL), null, 0),
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        declaredTreasury,
        List.of(),
        List.of());
  }

  private static ConwayBlockBody.BlockTransaction blockTx(long declaredTreasury, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx(declaredTreasury, valid),
        filled(20, 0),
        new WitnessSet(List.of()),
        filled(10, 0),
        null,
        valid);
  }

  private static Transaction.Input input(int fill) {
    return new Transaction.Input(filled(32, fill), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
