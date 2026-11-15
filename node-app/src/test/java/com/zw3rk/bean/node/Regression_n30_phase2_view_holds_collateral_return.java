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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>N30</b> — the phase-2 view of a block holds the collateral return of an earlier {@code
 * is_valid = false} transaction, so a later Plutus spend of it resolves.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}; the relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same text): a phase-2-invalid transaction leaves {@code
 * (collateralInputs ⋪ utxo) ∪ collOuts txBody} ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Rules/Utxo.hs:488-497}), and {@code collOuts} is the
 * collateral return output at {@code TxIn txId (length outputs)} ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:43-60}). Only the collateral
 * <em>inputs</em> must be key-locked; the return may sit at a script address.
 *
 * <p>The phase-2 recomputation threads a working view through the block and put only the outputs of
 * {@code is_valid = true} transactions into it. A later transaction that spends the return with a
 * Plutus script then found no input, bean's verdict read INVALID against the chain's {@code
 * is_valid = true}, and an enforcing follower refused a block every stock node takes.
 *
 * <p>The valid neighbours pin that nothing else became spendable: the regular outputs of the
 * invalid transaction stay out of the view, a missing return adds nothing, and a later spend that
 * really fails is still reported.
 */
final class Regression_n30_phase2_view_holds_collateral_return {

  /** {@code (lam x (con unit ()))}: succeeds whatever it is applied to. */
  private static final WitnessSet.PlutusScript VALIDATOR =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  /** Enterprise, script payment credential, testnet. */
  private static final byte[] SCRIPT_ADDRESS = scriptAddress();

  private static final Transaction.Input SCRIPT_INPUT = new Transaction.Input(filled(32, 0x0A), 0);
  private static final Transaction.Input COLLATERAL_INPUT =
      new Transaction.Input(filled(32, 0x0C), 0);

  private static final byte[] FAILED_ID = Blake2b.hash256(new byte[] {0x30, 1});
  private static final byte[] SPENDER_ID = Blake2b.hash256(new byte[] {0x30, 2});

  /** The failed transaction has ONE regular output, so its collateral return is output 1. */
  private static final Transaction.Input COLLATERAL_RETURN = new Transaction.Input(FAILED_ID, 1);

  private static final Transaction.Input FAILED_REGULAR_OUTPUT =
      new Transaction.Input(FAILED_ID, 0);

  private static final long AMPLE = 100_000_000;

  // ── (−) the false divergence ─────────────────────────────────────────────────────────────────

  @Test
  void aLaterPlutusSpendOfTheCollateralReturnIsNoPhase2Divergence() {
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(failedWithReturn(true), plutusSpend(COLLATERAL_RETURN, AMPLE, true)));

    List<String> divergences = monitor().phase2Divergences(body);

    assertEquals(
        List.of(),
        divergences,
        "the return is UTxO at (txId, |outputs|) once the invalid transaction is applied");
  }

  @Test
  void aPhase2EnforcingFollowerTakesThatBlock() {
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(failedWithReturn(true), plutusSpend(COLLATERAL_RETURN, AMPLE, true)));
    BlockValidator enforcing = monitor();
    enforcing.setPhase2Enforce(true);

    assertDoesNotThrow(
        () -> enforcing.check(10, body), "is_valid agrees with bean's verdict for both");
  }

  // ── (+) the valid neighbours ─────────────────────────────────────────────────────────────────

  @Test
  void theRegularOutputsOfAnInvalidTransactionStayOutOfTheView() {
    // Output 0 of the failed transaction is at the same script address, and is never created.
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(failedWithReturn(true), plutusSpend(FAILED_REGULAR_OUTPUT, AMPLE, true)));

    List<String> divergences = monitor().phase2Divergences(body);

    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("NOT JUDGED"), divergences.get(0));
    assertTrue(divergences.get(0).contains("resolved=false"), divergences.get(0));
  }

  @Test
  void anInvalidTransactionWithNoCollateralReturnAddsNothing() {
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(failedWithReturn(false), plutusSpend(COLLATERAL_RETURN, AMPLE, true)));

    List<String> divergences = monitor().phase2Divergences(body);

    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("NOT JUDGED"), divergences.get(0));
    assertTrue(divergences.get(0).contains("resolved=false"), divergences.get(0));
  }

  @Test
  void aSpendOfTheReturnThatReallyFailsIsStillReported() {
    // The script overruns a zero budget, yet the block says is_valid = true: a real divergence.
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(failedWithReturn(true), plutusSpend(COLLATERAL_RETURN, 0, true)));

    List<String> divergences = monitor().phase2Divergences(body);

    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(
        divergences.get(0).startsWith(HexFormat.of().formatHex(SPENDER_ID)), divergences.get(0));
  }

  @Test
  void theFailedTransactionItselfAgreesWithItsIsValidFlag() {
    // The fixture's premise: bean also finds the first transaction invalid (budget overrun).
    assertEquals(
        List.of(),
        monitor().phase2Divergences(new ConwayBlockBody(List.of(failedWithReturn(true)))));
  }

  // ── harness ──────────────────────────────────────────────────────────────────────────────────

  /** A validator (phase-1 monitor) over a view holding the script input and the collateral. */
  private static BlockValidator monitor() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(
        SCRIPT_INPUT,
        new UtxoEntry(2_000_000, Credential.scriptHash(VALIDATOR.scriptHash()), MultiAsset.EMPTY));
    view.put(
        COLLATERAL_INPUT,
        new UtxoEntry(5_000_000, Credential.keyHash(filled(28, 0x0C)), MultiAsset.EMPTY));
    return new BlockValidator(view, null, -1);
  }

  /**
   * An {@code is_valid = false} transaction: it spends the script input under a zero budget, which
   * the script overruns. Collateral is the key-locked input; the return, when present, goes to the
   * script address.
   */
  private static ConwayBlockBody.BlockTransaction failedWithReturn(boolean withReturn) {
    Transaction.Collateral collateral =
        new Transaction.Collateral(
            List.of(COLLATERAL_INPUT),
            withReturn
                ? new Transaction.Output(SCRIPT_ADDRESS, Transaction.Value.ada(3_000_000))
                : null,
            withReturn ? 2_000_000 : 5_000_000);
    Transaction tx =
        new Transaction(
            FAILED_ID,
            List.of(SCRIPT_INPUT),
            List.of(new Transaction.Output(SCRIPT_ADDRESS, Transaction.Value.ada(2_000_000))),
            0,
            0,
            0,
            Certificates.NONE,
            collateral);
    return blockTx(tx, 0, /* valid= */ false);
  }

  /** A transaction spending {@code input} with the validator, under {@code budget} per unit. */
  private static ConwayBlockBody.BlockTransaction plutusSpend(
      Transaction.Input input, long budget, boolean valid) {
    Transaction tx =
        new Transaction(
            SPENDER_ID,
            List.of(input),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1_000_000))),
            0);
    return blockTx(tx, budget, valid);
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      Transaction tx, long budget, boolean valid) {
    WitnessSet witnesses =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(VALIDATOR),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    new byte[0],
                    new byte[] {0x00},
                    budget,
                    budget)));
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(10, 0), witnesses, filled(10, 0), null, valid);
  }

  private static byte[] scriptAddress() {
    byte[] address = new byte[29];
    address[0] = 0x50;
    System.arraycopy(VALIDATOR.scriptHash(), 0, address, 1, 28);
    return address;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
