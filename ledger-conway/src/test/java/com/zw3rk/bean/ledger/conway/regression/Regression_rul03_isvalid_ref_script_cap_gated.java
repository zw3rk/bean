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
import com.zw3rk.bean.ledger.conway.LedgerDiff;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * <b>RUL-03-ISVALID</b> — the reference-script cap is a LEDGER rule that upstream runs only for a
 * phase-2-VALID transaction. bean ran it on the block path for chain-invalid transactions too.
 *
 * <p>cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Ledger.hs:377-381}:
 *
 * <pre>{@code
 * (utxoState', certStateAfterCERTS) <-
 *   if tx ^. isPhase2ValidTxL == Phase2Valid
 *     then do
 *       let txBody = tx ^. bodyTxL
 *       runTest $ validateTreasuryValue txBody (chainAccountState ^. casTreasuryL)
 *       runTest $ validateRefScriptSize pp (utxoState ^. utxoL) tx
 * }</pre>
 *
 * and {@code Dijkstra/Rules/Ledger.hs:419-423} gates {@code validateAllRefScriptSize} the same way.
 * On the {@code Phase2Invalid} arm the transaction only forfeits its collateral.
 *
 * <p><b>What that cost.</b> A canonical block may carry an {@code is_valid = false} transaction
 * whose inputs pull in more than the cap. Every stock node accepts that block. bean rejected the
 * transaction, so in enforce mode it refused a block the network adopted — the #156 false-reject
 * class that wedged a mainnet follower.
 *
 * <p>The positive half matters as much: a chain-VALID transaction over the cap must still be
 * rejected, under Conway's constant and under a Dijkstra parameter set's governed cap.
 */
final class Regression_rul03_isvalid_ref_script_cap_gated {

  private static final long CONWAY_CAP = LedgerValidator.MAX_REF_SCRIPT_SIZE_PER_TX; // 204 800
  private static final long GOVERNED_CAP = 100_000L;

  private static final Transaction.Input REGULAR = input(0x01);
  private static final Transaction.Input REFERENCE = input(0x02);
  private static final Transaction.Input COLLATERAL = input(0x03);
  private static final long FUNDED = 2_000_000L;

  // ---- (−) the false reject: a chain-invalid tx over the cap -----------------------------------

  @Test
  void aChainInvalidTxOverTheConwayCapIsAccepted() {
    LedgerValidator v = conwayValidator(CONWAY_CAP + 1);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(blockTx(false)),
        "upstream checks the reference-script cap only on the Phase2Valid arm");
  }

  @Test
  void aChainInvalidTxOverTheGovernedDijkstraCapIsAccepted() {
    LedgerValidator v = governedValidator(GOVERNED_CAP + 1);
    assertDoesNotThrow(
        () -> v.applyBlockTransaction(blockTx(false)),
        "Dijkstra gates validateAllRefScriptSize on Phase2Valid as well");
  }

  @Test
  void aChainInvalidTxOverTheCapStillForfeitsOnlyItsCollateral() {
    LedgerValidator v = conwayValidator(CONWAY_CAP + 1);
    v.beginBlock();
    v.applyBlockTransaction(blockTx(false));
    LedgerDiff diff = v.endBlock();
    assertEquals(
        Set.of(COLLATERAL),
        diff.consumed().keySet(),
        "the Phase2Invalid arm consumes the collateral, never the regular input");
  }

  // ---- (+) the cap still binds on a chain-valid tx ----------------------------------------------

  @Test
  void aChainValidTxOverTheConwayCapIsRejected() {
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> conwayValidator(CONWAY_CAP + 1).applyBlockTransaction(blockTx(true)));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(CONWAY_CAP + 1, CONWAY_CAP),
        rejected.structuredError().orElse(null),
        rejected.getMessage());
  }

  @Test
  void aChainValidTxOverTheGovernedDijkstraCapIsRejected() {
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> governedValidator(GOVERNED_CAP + 1).applyBlockTransaction(blockTx(true)));
    assertEquals(
        new ConwayApplyTxErr.RefScriptsSizeTooBig(GOVERNED_CAP + 1, GOVERNED_CAP),
        rejected.structuredError().orElse(null),
        rejected.getMessage());
  }

  @Test
  void aChainValidTxAtTheCapIsAccepted() {
    assertDoesNotThrow(
        () -> conwayValidator(CONWAY_CAP).applyBlockTransaction(blockTx(true)),
        "the bound is inclusive on the valid arm too");
  }

  // ---- fixtures --------------------------------------------------------------------------------

  /** No pparams: the validator falls back to Conway's constant cap. */
  private static LedgerValidator conwayValidator(long refScriptBytes) {
    return new LedgerValidator(utxo(refScriptBytes));
  }

  /** A Dijkstra-shaped parameter set whose governed {@code maxRefScriptSizePerTx} is lowered. */
  private static LedgerValidator governedValidator(long refScriptBytes) {
    ProtocolParams pp =
        new ProtocolParams(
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
            null,
            Ratio.ZERO,
            Ratio.ZERO,
            0,
            0,
            0,
            0,
            0,
            GOVERNED_CAP);
    return new LedgerValidator(utxo(refScriptBytes), pp);
  }

  private static Map<Transaction.Input, UtxoEntry> utxo(long refScriptBytes) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(REGULAR, UtxoEntry.ofCoin(FUNDED));
    utxo.put(REFERENCE, new UtxoEntry(FUNDED, null, MultiAsset.EMPTY, (int) refScriptBytes));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    return utxo;
  }

  /** Spends REGULAR, references REFERENCE, pledges COLLATERAL; balanced and fee-free. */
  private static ConwayBlockBody.BlockTransaction blockTx(boolean valid) {
    Transaction tx =
        new Transaction(
            filled(32, valid ? 0x7A : 0x7B),
            List.of(REGULAR),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(FUNDED))),
            0L, // fee
            0L, // withdrawals total
            0L, // donation
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0),
            List.of(), // requiredSigners
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(REFERENCE),
            -1, // declared network id
            -1L, // currentTreasuryValue
            List.of(), // requiredKeyWitnesses
            List.of(), // withdrawals
            List.of(), // requiredScriptWitnesses
            false);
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
