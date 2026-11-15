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
import org.junit.jupiter.api.Test;

/**
 * <b>ISVALID-GAPS item 4</b>: the Conway BBODY reference-script cap was not implemented.
 * cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Bbody.hs:323} runs {@code
 * validateBodyRefScriptsSizeTooBig pp blockBody (ls ^. utxoL)} before LEDGERS, against the parent
 * UTxO, with a 1 MiB constant cap ({@code Conway/PParams.hs:983}). {@code
 * totalRefScriptSizeInBlock} ({@code :366-379}) counts every transaction, chain-invalid ones too.
 * Up to protocol version 10 each is measured against the parent UTxO; from 11 the UTxO grows with
 * the outputs (valid) or the collateral return (invalid) of the transactions before it.
 *
 * <p>The block path counts and logs a violation ({@link MonitoredRule#REF_SCRIPT_BLOCK_CAP}) and
 * rejects only when that rule is enforced.
 */
final class Regression_isvalid_gaps_block_ref_script_cap {

  private static final int SIX_HUNDRED_KIB = 600 * 1024;

  private static final Transaction.Input HEAVY_A = input(0x01);
  private static final Transaction.Input HEAVY_B = input(0x02);
  private static final Transaction.Input PLAIN = input(0x03);

  @Test
  void twoValidTxsOverTheCapAreCounted() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): REF_SCRIPT_BLOCK_CAP now enforces by
    // default; this test's own intent is the count-only path, so it selects that explicitly.
    LedgerValidator v = validator(10);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, false);
    v.checkBlockRefScriptSize(List.of(refTx(0x51, HEAVY_A, true), refTx(0x52, HEAVY_B, true)));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.REF_SCRIPT_BLOCK_CAP));
  }

  @Test
  void aChainInvalidTxCountsTowardsTheCap() {
    LedgerValidator v = validator(10);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                v.checkBlockRefScriptSize(
                    List.of(refTx(0x53, HEAVY_A, true), refTx(0x54, HEAVY_B, false))));
    assertTrue(rejected.getMessage().contains("BodyRefScriptsSizeTooBig"), rejected.getMessage());
  }

  @Test
  void oneTxUnderTheCapIsNotCounted() {
    LedgerValidator v = validator(10);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);
    assertDoesNotThrow(() -> v.checkBlockRefScriptSize(List.of(refTx(0x55, HEAVY_A, true))));
  }

  @Test
  void upToVersion10AnOutputCreatedInTheBlockResolvesToNothing() {
    LedgerValidator v = validator(10);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);
    assertDoesNotThrow(() -> v.checkBlockRefScriptSize(chainedBlock()));
  }

  @Test
  void fromVersion11AnOutputCreatedInTheBlockCounts() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): REF_SCRIPT_BLOCK_CAP now enforces by
    // default; this test's own intent is the count-only path, so it selects that explicitly.
    LedgerValidator v = validator(11);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, false);
    v.checkBlockRefScriptSize(chainedBlock());
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.REF_SCRIPT_BLOCK_CAP));
  }

  @Test
  void dijkstraIsNotJudged() {
    LedgerValidator v = validator(12);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);
    assertDoesNotThrow(
        () ->
            v.checkBlockRefScriptSize(
                List.of(refTx(0x56, HEAVY_A, true), refTx(0x57, HEAVY_B, true))),
        "Dijkstra's cap is the governed pparam 34, which bean does not model");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /**
   * tx 1 spends HEAVY_A (600 KiB) and creates an output carrying a 600 KiB script; tx 2 references
   * that new output. 600 KiB against the parent UTxO, 1200 KiB against the growing one.
   */
  private static List<ConwayBlockBody.BlockTransaction> chainedBlock() {
    Transaction.Output deploy =
        new Transaction.Output(
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
            Transaction.Value.ada(1),
            0,
            0,
            null,
            null,
            null,
            null,
            SIX_HUNDRED_KIB);
    Transaction first = tx(0x58, List.of(HEAVY_A), List.of(), List.of(deploy));
    Transaction.Input deployed = new Transaction.Input(first.txId(), 0);
    Transaction second = tx(0x59, List.of(PLAIN), List.of(deployed), List.of());
    return List.of(blockTx(first, true), blockTx(second, true));
  }

  private static LedgerValidator validator(int protocolMajor) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(HEAVY_A, new UtxoEntry(1, null, MultiAsset.EMPTY, SIX_HUNDRED_KIB));
    utxo.put(HEAVY_B, new UtxoEntry(1, null, MultiAsset.EMPTY, SIX_HUNDRED_KIB));
    utxo.put(PLAIN, UtxoEntry.ofCoin(1));
    LedgerValidator v = new LedgerValidator(utxo);
    v.setProtocolMajor(protocolMajor);
    return v;
  }

  /** Spends {@link #PLAIN} and reads {@code heavy} as a reference input. */
  private static ConwayBlockBody.BlockTransaction refTx(
      int id, Transaction.Input heavy, boolean valid) {
    return blockTx(tx(id, List.of(PLAIN), List.of(heavy), List.of()), valid);
  }

  private static Transaction tx(
      int id,
      List<Transaction.Input> inputs,
      List<Transaction.Input> referenceInputs,
      List<Transaction.Output> outputs) {
    return new Transaction(
        filled(32, id),
        inputs,
        outputs,
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        referenceInputs,
        -1,
        -1,
        List.of(),
        List.of());
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, valid);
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
