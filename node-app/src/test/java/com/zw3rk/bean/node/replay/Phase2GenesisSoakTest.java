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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * +/- coverage for the {@code --phase2} from-genesis hook (ADR-0027, Incr 1). Drives {@link
 * Phase2GenesisSoak#checkConwayBlock} — the same per-block path {@link
 * Phase2GenesisSoak#observeChunk} runs on settled Conway blocks — on constructed {@link
 * ConwayBlockBody} fixtures, asserting the divergence classification against the chain's {@code
 * is_valid} flag:
 *
 * <ul>
 *   <li><b>+ no divergence</b>: a Plutus tx the chain marked {@code is_valid=true} that bean's
 *       phase-2 also computes VALID — {@code match} increments, no divergence.
 *   <li><b>− DANGEROUS</b>: the validator SUCCEEDS but the tx is marked {@code is_valid=false} —
 *       bean VALID, chain rejected: the safety-property divergence ({@code dangerous}).
 *   <li><b>− SAFE-DIRECTION</b>: bean computes INVALID (no script resolves the redeemer) but the tx
 *       is marked {@code is_valid=true} — conservative ({@code safeDirection}).
 * </ul>
 *
 * <p>The trivial V3 validator + the script-locked-output spend mirror {@code
 * BlockValidatorTest.phase2EnforceHaltsOnAnIsValidDivergence} (the HE-C6 fixture) — reused, not
 * reinvented. No cost-model pparams are wired (the trivial script's tiny budget passes under the
 * default model); {@code SlotTime} is {@code null} (no time-locked validator in the fixture).
 */
final class Phase2GenesisSoakTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A trivial V3 validator {@code (lam x (con unit ()))} — ignores its arg and ends in unit, as a
   * V3 script must (X54); canonical uplc flat.
   */
  private static WitnessSet.PlutusScript trivialV3Validator() {
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, HEX.parseHex("450101002499"));
  }

  /** A SPEND redeemer with a generous declared budget — the trivial script costs near-nothing. */
  private static WitnessSet.Redeemer spendRedeemer() {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 100_000_000, 100_000_000);
  }

  /**
   * A SPEND redeemer with a <em>tiny</em> declared budget — even the trivial validator overruns it
   * in restricting mode, modelling a tx whose declared exUnits fall below what bean's (current,
   * byte-exact) evaluator costs. bean rejects it as over-budget; the chain marked it {@code
   * is_valid=true}, so this is a conservative SAFE-DIRECTION over-count (the honest classification
   * — a real over-count, to be fixed by pinning the ScriptContext-reconstruction difference, not
   * reclassified away — see lode/research/plutus/preconway-v1v2-budget-no-evaluator-drift.md).
   */
  private static WitnessSet.Redeemer tinyBudgetSpendRedeemer() {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x00}, 1, 1);
  }

  /** A witness set carrying the trivial V3 validator + one SPEND redeemer. */
  private static WitnessSet plutusWitnessSet(WitnessSet.PlutusScript validator) {
    return plutusWitnessSet(validator, spendRedeemer());
  }

  /** A witness set carrying the trivial V3 validator + an explicit SPEND redeemer. */
  private static WitnessSet plutusWitnessSet(
      WitnessSet.PlutusScript validator, WitnessSet.Redeemer redeemer) {
    return new WitnessSet(
        List.of(), // vkey
        List.of(), // native
        List.of(), // plutusV1
        List.of(), // plutusV2
        List.of(validator), // plutusV3
        List.of(), // datums
        List.of(redeemer));
  }

  /**
   * An empty (no Plutus) witness set — to manufacture an unresolvable redeemer for SAFE-DIRECTION.
   */
  private static WitnessSet redeemerOnlyWitnessSet() {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(spendRedeemer()));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      Transaction tx, WitnessSet ws, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, valid);
  }

  /**
   * Build a tx spending {@code input} (a script-locked output) and seed that input into the soak's
   * carried full-output UTxO from the supplied locking output — so the SPEND redeemer's validator
   * resolves exactly as it would against the carried chain UTxO.
   */
  private static Transaction spendingTx(byte[] txId, Transaction.Input input) {
    return new Transaction(
        txId,
        List.of(input),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1_000_000))),
        0);
  }

  /** Seed the soak's carried UTxO with a script-locked 2-ada output at {@code input}. */
  private static void seedScriptLockedInput(
      Phase2GenesisSoak soak, Transaction.Input input, WitnessSet.PlutusScript validator) {
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50; // enterprise, script-payment, testnet → payment credential = script hash
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);
    soak.seed(
        input,
        LedgerValidator.entryOf(
            new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))));
  }

  @Test
  void positiveScriptTxAgreesWithIsValidTrue() {
    // The trivial validator SUCCEEDS and the chain marked the tx is_valid=true → bean agrees.
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    WitnessSet.PlutusScript validator = trivialV3Validator();
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {1}), 0);
    seedScriptLockedInput(soak, in, validator);

    Transaction tx = spendingTx(Blake2b.hash256(new byte[] {2}), in);
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(blockTx(tx, plutusWitnessSet(validator), true)));

    soak.checkConwayBlock(body);

    assertEquals(1, soak.conwayScriptTxs(), "one script-bearing tx evaluated");
    assertEquals(1, soak.redeemersEvaluated(), "one redeemer evaluated");
    assertEquals(1, soak.matched(), "bean's verdict matches is_valid=true");
    assertEquals(0, soak.dangerous(), "no dangerous divergence");
    assertEquals(0, soak.safeDirection(), "no safe-direction divergence");
    assertEquals(0, soak.threw(), "no evaluation threw");
  }

  @Test
  void missingReferenceIsNotClassifiedAsAScriptVerdict() {
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    WitnessSet.PlutusScript validator = trivialV3Validator();
    Transaction.Input spend = new Transaction.Input(Blake2b.hash256(new byte[] {61}), 0);
    Transaction.Input missing = new Transaction.Input(Blake2b.hash256(new byte[] {62}), 0);
    seedScriptLockedInput(soak, spend, validator);
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {63}),
            List.of(spend),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1_000_000))),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(missing),
            -1,
            -1,
            List.of(),
            List.of());
    soak.checkConwayBlock(
        new ConwayBlockBody(List.of(blockTx(tx, plutusWitnessSet(validator), true))));
    assertEquals(1, soak.unjudged());
    assertEquals(0, soak.matched());
    assertEquals(0, soak.dangerous());
    assertEquals(0, soak.safeDirection());
    assertEquals(0, soak.threw());
  }

  @Test
  void dangerousWhenValidatorSucceedsButIsValidFalse() {
    // HE-C6 (reused): the trivial validator SUCCEEDS but the tx is marked is_valid=false → bean
    // computes VALID where the chain rejected: the DANGEROUS class (the enforce-safety violation).
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    WitnessSet.PlutusScript validator = trivialV3Validator();
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {11}), 0);
    seedScriptLockedInput(soak, in, validator);

    Transaction tx = spendingTx(Blake2b.hash256(new byte[] {12}), in);
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(blockTx(tx, plutusWitnessSet(validator), false)));

    soak.checkConwayBlock(body);

    assertEquals(1, soak.conwayScriptTxs(), "one script-bearing tx evaluated");
    assertEquals(1, soak.dangerous(), "bean VALID but is_valid=false ⇒ DANGEROUS");
    assertEquals(0, soak.matched(), "verdicts disagree");
    assertEquals(0, soak.safeDirection(), "not a safe-direction divergence");
  }

  @Test
  void safeDirectionWhenScriptUnresolvableButIsValidTrue() {
    // A redeemer with NO resolving script (no witness-set validator, no reference script in the
    // carried UTxO) → bean's phase-2 computes INVALID ("no Plutus script found"). The chain marked
    // the tx is_valid=true → the conservative SAFE-DIRECTION class (bean rejects what the chain
    // accepted), not the safety-violating DANGEROUS class.
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    // Seed the spent input as a plain output (no resolvable Plutus script for the SPEND redeemer).
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {21}), 0);
    soak.seed(
        in,
        LedgerValidator.entryOf(
            new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(2_000_000))));

    Transaction tx = spendingTx(Blake2b.hash256(new byte[] {22}), in);
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(blockTx(tx, redeemerOnlyWitnessSet(), true)));

    soak.checkConwayBlock(body);

    assertEquals(1, soak.conwayScriptTxs(), "the redeemer-bearing tx is script-bearing");
    assertEquals(1, soak.safeDirection(), "bean INVALID but is_valid=true ⇒ SAFE-DIRECTION");
    assertEquals(0, soak.dangerous(), "no dangerous divergence (the safety property holds)");
    assertEquals(0, soak.matched(), "verdicts disagree");
  }

  @Test
  void budgetOverrunOfLogicallyValidScriptIsSafeDirection() {
    // A logically-valid script that overruns its declared exUnits — modelled here by a tiny
    // (mem=1,steps=1) declared budget the trivial validator cannot fit. The chain marked the tx
    // is_valid=true. bean's restricting-mode eval throws BudgetExhausted ⇒ bean INVALID where the
    // chain accepted = a conservative SAFE-DIRECTION over-count. It is NOT reclassified away (the
    // pre-Conway over-counts are real over-counts to be fixed by pinning the
    // ScriptContext-reconstruction difference — lode/research/plutus/
    // preconway-v1v2-budget-no-evaluator-drift.md), and it is never DANGEROUS.
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    WitnessSet.PlutusScript validator = trivialV3Validator();
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {31}), 0);
    seedScriptLockedInput(soak, in, validator);

    Transaction tx = spendingTx(Blake2b.hash256(new byte[] {32}), in);
    ConwayBlockBody body =
        new ConwayBlockBody(
            List.of(blockTx(tx, plutusWitnessSet(validator, tinyBudgetSpendRedeemer()), true)));

    soak.checkConwayBlock(body);

    assertEquals(1, soak.conwayScriptTxs(), "one script-bearing tx evaluated");
    assertEquals(
        1,
        soak.safeDirection(),
        "budget overrun of a logically-valid script ⇒ conservative SAFE-DIRECTION over-count");
    assertEquals(0, soak.dangerous(), "no dangerous divergence (the safety property holds)");
    assertEquals(0, soak.matched(), "the restricting-mode verdict (INVALID) does not match");
  }

  @Test
  void unresolvableScriptIsSafeDirection() {
    // A redeemer with NO resolvable script is a safe-direction false-reject (the script cannot even
    // be found), bean INVALID where the chain accepted. (Same fixture as
    // safeDirectionWhenScriptUnresolvableButIsValidTrue.)
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {41}), 0);
    soak.seed(
        in,
        LedgerValidator.entryOf(
            new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(2_000_000))));

    Transaction tx = spendingTx(Blake2b.hash256(new byte[] {42}), in);
    ConwayBlockBody body =
        new ConwayBlockBody(List.of(blockTx(tx, redeemerOnlyWitnessSet(), true)));

    soak.checkConwayBlock(body);

    assertEquals(1, soak.safeDirection(), "an unresolvable script is a real safe-direction reject");
    assertEquals(0, soak.dangerous(), "no dangerous divergence");
  }

  @Test
  void earlySegwitBlockDecodesViaObserveChunkWithoutCrash() {
    // Regression (the G2 from-genesis soak found this): observeChunk decoded via BlockView — the
    // Conway-only block-fetch view, whose bodySegments() is EMPTY for the earlier segwit eras — so
    // ConwayBlockBody.decode threw ArrayIndexOutOfBoundsException at the FIRST non-Byron (Shelley)
    // block. observeChunk must decode EVERY segwit era from the cardanoBlock body segments
    // directly.
    // Feed a minimal empty Shelley block (arm 2 — Shelley/Allegra/Mary's 4-item shape, no
    // invalid_transactions) then a minimal empty Conway block (the Conway arm — 5 items) through
    // observeChunk: it must not throw, must carry the Shelley block, and must count the Conway one.
    int conwayArm = Era.CONWAY.blockArm();
    // [arm, [header, bodies=[], witnessSets=[], aux={}]]
    byte[] shelley = {
      (byte) 0x82, 0x02, (byte) 0x84, (byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0xA0
    };
    // [arm, [header, bodies=[], witnessSets=[], aux={}, invalid=[]]]
    byte[] conway = {
      (byte) 0x82,
      (byte) conwayArm,
      (byte) 0x85,
      (byte) 0x80,
      (byte) 0x80,
      (byte) 0x80,
      (byte) 0xA0,
      (byte) 0x80
    };
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    soak.observeChunk(
        List.of(
            new ImmutableChunk.BlockSlice(2, MemorySegment.ofArray(shelley)),
            new ImmutableChunk.BlockSlice(conwayArm, MemorySegment.ofArray(conway))));
    assertEquals(
        1, soak.conwayBlocks(), "the Conway block decoded + observed (no BlockView crash)");
    assertEquals(0, soak.conwayScriptTxs(), "both blocks empty — no script txs");
    assertEquals(0, soak.dangerous(), "no dangerous divergence");
  }

  /**
   * N37. A phase-2-failed (is_valid=false) tx consumes its collateral inputs and creates its
   * collateral return at index #regular-outputs: cardano-ledger a8202cd7f3
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/Collateral.hs:43-61 (collOuts, mkCollateralTxIn);
   * identical in conway-1.22.1.0.
   */
  @Test
  void failedTxConsumesCollateralAndCreatesTheReturn() {
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    Transaction.Input col = new Transaction.Input(Blake2b.hash256(new byte[] {31}), 0);
    soak.seed(
        col,
        LedgerValidator.entryOf(
            new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(5_000_000))));
    byte[] txId = Blake2b.hash256(new byte[] {32});
    Transaction.Output ret =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11), Transaction.Value.ada(3_000_000));
    Transaction tx =
        new Transaction(
            txId,
            List.of(),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1_000_000))),
            0,
            0,
            0,
            com.zw3rk.bean.ledger.conway.Certificates.NONE,
            new Transaction.Collateral(List.of(col), ret, 2_000_000));

    soak.checkConwayBlock(
        new ConwayBlockBody(List.of(blockTx(tx, redeemerOnlyWitnessSet(), false))));

    assertEquals(null, soak.carried(col), "collateral input is spent");
    assertEquals(
        3_000_000L, soak.carried(new Transaction.Input(txId, 1)).coin(), "return at index 1");
    assertEquals(null, soak.carried(new Transaction.Input(txId, 0)), "regular output not created");
  }

  /** N37 neighbour: a valid tx keeps its collateral untouched and creates its regular outputs. */
  @Test
  void validTxLeavesCollateralAlone() {
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    Transaction.Input col = new Transaction.Input(Blake2b.hash256(new byte[] {33}), 0);
    soak.seed(
        col,
        LedgerValidator.entryOf(
            new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(5_000_000))));
    byte[] txId = Blake2b.hash256(new byte[] {34});
    Transaction tx =
        new Transaction(
            txId,
            List.of(),
            List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1_000_000))),
            0,
            0,
            0,
            com.zw3rk.bean.ledger.conway.Certificates.NONE,
            new Transaction.Collateral(List.of(col), null, 0));

    soak.checkConwayBlock(
        new ConwayBlockBody(List.of(blockTx(tx, redeemerOnlyWitnessSet(), true))));

    assertEquals(5_000_000L, soak.carried(col).coin(), "collateral untouched");
    assertEquals(1_000_000L, soak.carried(new Transaction.Input(txId, 0)).coin());
  }
}
