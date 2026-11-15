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

import com.zw3rk.bean.ledger.conway.Certificates;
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
 * WS64 item 1: {@link LedgerValidator#lastEnforcedBlockRejectionCause()} is the side channel {@code
 * BlockValidator.check} reads to name WHICH individually-enforced rule caused a block-path
 * rejection, for the follow loop's wedge-forensics log line. It must be empty before anything
 * fires, hold the firing {@link MonitoredRule}'s name right after an enforced block-path violation,
 * survive the per-tx catch that {@code BlockValidator.divergencesInAccountsPass} wraps every {@code
 * applyBlockTransaction} call in (so it is readable by the caller, not just inside the throw), and
 * reset at {@link LedgerValidator#beginBlock()} so a PREVIOUS block's cause never leaks into the
 * next.
 */
final class Regression_ws64_last_enforced_block_rejection_cause {

  private static final long TREASURY = 1_500_000_000_000_000L;
  private static final Transaction.Input SPENT = input(0x01);
  private static final Transaction.Input COLLATERAL = input(0x02);
  private static final long FUNDED = 10_000_000L;

  @Test
  void emptyBeforeAnyRejection() {
    LedgerValidator v = validator();
    assertTrue(v.lastEnforcedBlockRejectionCause().isEmpty());
  }

  @Test
  void namesTheMonitoredRuleAfterAnEnforcedBlockPathViolation() {
    LedgerValidator v = validator();
    v.setBlockEnforce(MonitoredRule.TREASURY_VALUE, true);
    assertThrows(
        ValidationException.class, () -> v.applyBlockTransaction(blockTx(TREASURY - 1), 0L));
    assertEquals(
        MonitoredRule.TREASURY_VALUE.name(), v.lastEnforcedBlockRejectionCause().orElseThrow());
  }

  @Test
  void stillEmptyWhenTheRuleIsOnlyMonitored() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): TREASURY_VALUE now enforces by default
    // (MonitoredRule.DEFAULT_ENFORCED); this test's own intent is the monitor-only path, so it
    // selects that explicitly instead of relying on the old implicit default.
    LedgerValidator v = validator();
    v.setBlockEnforce(
        MonitoredRule.TREASURY_VALUE, false); // TREASURY_VALUE not enforced — monitor-only
    v.applyBlockTransaction(blockTx(TREASURY - 1), 0L); // does not throw (monitor-only)
    assertTrue(
        v.lastEnforcedBlockRejectionCause().isEmpty(),
        "a monitored-but-not-enforced divergence must not look like an enforced one");
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.TREASURY_VALUE));
  }

  @Test
  void beginBlockForgetsThePreviousBlocksCause() {
    LedgerValidator v = validator();
    v.setBlockEnforce(MonitoredRule.TREASURY_VALUE, true);
    assertThrows(
        ValidationException.class, () -> v.applyBlockTransaction(blockTx(TREASURY - 1), 0L));
    assertTrue(v.lastEnforcedBlockRejectionCause().isPresent(), "precondition");

    v.beginBlock(); // the block-path driver calls this once per block it judges
    assertTrue(
        v.lastEnforcedBlockRejectionCause().isEmpty(),
        "a fresh block pass must not inherit the previous block's cause");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static OptionalLong treasuryInEpoch(long epoch) {
    return OptionalLong.of(TREASURY);
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(FUNDED));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator v = new LedgerValidator(utxo);
    v.setEpochOfSlot(slot -> 0L);
    v.setTreasury(Regression_ws64_last_enforced_block_rejection_cause::treasuryInEpoch);
    return v;
  }

  private static Transaction tx(long declaredTreasury) {
    return new Transaction(
        filled(32, 0x5A),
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

  private static ConwayBlockBody.BlockTransaction blockTx(long declaredTreasury) {
    return new ConwayBlockBody.BlockTransaction(
        tx(declaredTreasury), filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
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
