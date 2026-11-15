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
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>DIJKSTRA-REFSCRIPT-CAPS item 1</b>: the block rule {@code checkBlockRefScriptSize} ({@link
 * MonitoredRule#REF_SCRIPT_BLOCK_CAP}) skipped every Dijkstra block.
 *
 * <p>Dijkstra's BBODY calls Conway's {@code validateBodyRefScriptsSizeTooBig pp blockBody (ls ^.
 * utxoL)} (cardano-ledger {@code a8202cd7f3}, identical at the w38 ledger pin {@code d93c6546}:
 * {@code Dijkstra/Rules/Bbody.hs:372}), with {@code ppMaxRefScriptSizePerBlockG} now the governed
 * {@code maxRefScriptSizePerBlock} (update key 34). The count is Conway's {@code
 * totalRefScriptSizeInBlock} over {@code txSeqBlockBodyL}: the ranking block's own top-level
 * transactions, chain-invalid ones included, against a UTxO that grows with each transaction's
 * outputs (protocol version above 10). Sub-transactions and endorser-block transactions are not
 * part of that sequence.
 *
 * <p>Still count-and-log by default; {@code -Dcardano.bean.refScriptBlockCap.blockEnforce=true}
 * rejects.
 */
final class Regression_dijkstra_block_ref_script_cap {

  private static final int DIJKSTRA = 12;
  private static final int SIX_HUNDRED_KIB = 600 * 1024;

  private static final Transaction.Input HEAVY_A = input(0x01);
  private static final Transaction.Input HEAVY_B = input(0x02);
  private static final Transaction.Input PLAIN = input(0x03);

  @Test
  void overTheGovernedCapIsCounted() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): REF_SCRIPT_BLOCK_CAP now enforces by
    // default; this test's own intent is the count-only path, so it selects that explicitly.
    LedgerValidator v = validator(1024 * 1024);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, false);
    v.checkBlockRefScriptSize(List.of(refTx(0x61, HEAVY_A, true), refTx(0x62, HEAVY_B, true)));
    assertEquals(
        1,
        v.monitoredDivergenceCount(MonitoredRule.REF_SCRIPT_BLOCK_CAP),
        "1228800 bytes against a governed 1048576");
  }

  @Test
  void aLoweredGovernedCapJudgesASingleTransaction() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): REF_SCRIPT_BLOCK_CAP now enforces by
    // default; this test's own intent is the count-only path, so it selects that explicitly.
    LedgerValidator v = validator(409_600);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, false);
    v.checkBlockRefScriptSize(List.of(refTx(0x63, HEAVY_A, true)));
    assertEquals(
        1,
        v.monitoredDivergenceCount(MonitoredRule.REF_SCRIPT_BLOCK_CAP),
        "614400 bytes against a governed 409600: the cap is the parameter, not Conway's 1 MiB");
  }

  @Test
  void aRaisedGovernedCapIsNotConwaysConstant() {
    LedgerValidator v = validator(2 * 1024 * 1024);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);
    assertDoesNotThrow(
        () ->
            v.checkBlockRefScriptSize(
                List.of(refTx(0x64, HEAVY_A, true), refTx(0x65, HEAVY_B, true))),
        "1228800 bytes is within a governed 2097152");
  }

  @Test
  void enforcedTheBlockIsRejectedAndAnInvalidTxCounts() {
    LedgerValidator v = validator(1024 * 1024);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                v.checkBlockRefScriptSize(
                    List.of(refTx(0x66, HEAVY_A, true), refTx(0x67, HEAVY_B, false))));
    assertTrue(rejected.getMessage().contains("BodyRefScriptsSizeTooBig"), rejected.getMessage());
    assertTrue(rejected.getMessage().contains("1048576"), rejected.getMessage());
  }

  @Test
  void anOutputCreatedEarlierInTheBlockCounts() {
    // Owner approval 2026-10-01 (WS65 pinned defaults): REF_SCRIPT_BLOCK_CAP now enforces by
    // default; this test's own intent is the count-only path, so it selects that explicitly.
    LedgerValidator v = validator(1024 * 1024);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, false);
    v.checkBlockRefScriptSize(chainedBlock());
    assertEquals(
        1,
        v.monitoredDivergenceCount(MonitoredRule.REF_SCRIPT_BLOCK_CAP),
        "Dijkstra is above version 10: the growing UTxO resolves the deployed script");
  }

  @Test
  void aNormalBlockUnderTheCapIsNotCounted() {
    LedgerValidator v = validator(1024 * 1024);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);
    List<ConwayBlockBody.BlockTransaction> block = new ArrayList<>();
    for (int i = 0; i < 20; i++) {
      block.add(blockTx(tx(0x70 + i, List.of(PLAIN), List.of(), List.of()), true));
    }
    block.add(refTx(0x69, HEAVY_A, true));
    assertDoesNotThrow(() -> v.checkBlockRefScriptSize(block));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.REF_SCRIPT_BLOCK_CAP));
  }

  @Test
  void withoutParametersADijkstraBlockIsNotJudged() {
    LedgerValidator v = new LedgerValidator(utxo());
    v.setProtocolMajor(DIJKSTRA);
    v.setBlockEnforce(MonitoredRule.REF_SCRIPT_BLOCK_CAP, true);
    assertDoesNotThrow(
        () ->
            v.checkBlockRefScriptSize(
                List.of(refTx(0x6A, HEAVY_A, true), refTx(0x6B, HEAVY_B, true))),
        "the Dijkstra cap is a protocol parameter; with none there is nothing to judge against");
  }

  // ---- fixtures --------------------------------------------------------------------------------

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
    Transaction first = tx(0x5A, List.of(HEAVY_A), List.of(), List.of(deploy));
    Transaction.Input deployed = new Transaction.Input(first.txId(), 0);
    Transaction second = tx(0x5B, List.of(PLAIN), List.of(deployed), List.of());
    return List.of(blockTx(first, true), blockTx(second, true));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(HEAVY_A, new UtxoEntry(1, null, MultiAsset.EMPTY, SIX_HUNDRED_KIB));
    utxo.put(HEAVY_B, new UtxoEntry(1, null, MultiAsset.EMPTY, SIX_HUNDRED_KIB));
    utxo.put(PLAIN, UtxoEntry.ofCoin(1));
    return utxo;
  }

  /** A Dijkstra validator whose parameters carry a governed {@code maxRefScriptSizePerBlock}. */
  private static LedgerValidator validator(long maxRefScriptSizePerBlock) {
    LedgerValidator v = new LedgerValidator(utxo(), pparams(maxRefScriptSizePerBlock));
    v.setProtocolMajor(DIJKSTRA);
    return v;
  }

  private static ProtocolParams pparams(long maxRefScriptSizePerBlock) {
    return new ProtocolParams(
        0,
        0,
        0,
        0,
        0,
        0,
        Ratio.ZERO,
        0,
        0,
        0,
        0,
        0,
        0,
        CostModels.EMPTY,
        Ratio.ZERO,
        Ratio.ZERO,
        0,
        0,
        0,
        0,
        0,
        204_800,
        maxRefScriptSizePerBlock);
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
