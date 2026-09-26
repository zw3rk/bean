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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for ADR-0027 <b>G3</b> — the pre-Conway phase-2 backfill. Before G3, {@link
 * Phase2GenesisSoak#observeChunk} phase-2-evaluated only the Conway block arm; an Alonzo (PlutusV1)
 * or Babbage (PlutusV1/V2) script tx fell through to {@code applyOutputsAndConsume} — its outputs
 * were carried but its scripts were <b>never evaluated</b> (the comment literally said "Incr 3
 * backfill"). G3 routes the Alonzo (arm {@code 5}) and Babbage (arm {@code 6}) block arms through
 * the same era-agnostic per-era phase-2 check as Conway.
 *
 * <p>This drives a constructed <b>Alonzo V1</b> block and a constructed <b>Babbage V2</b> block
 * through the production per-era path ({@link Phase2GenesisSoak#checkBlock}, the exact method
 * {@link Phase2GenesisSoak#observeChunk} dispatches Alonzo/Babbage/Conway to) and asserts that each
 * script tx is <b>evaluated</b> — its verdict matched against the chain's {@code is_valid}, the
 * per-era tally incremented — rather than silently carried. The trivial 3-arg validators (datum,
 * redeemer, context — the V1/V2 SPEND calling convention) evaluate to a constant within their
 * declared budget, so the chain's {@code is_valid=true} and bean's recomputed verdict agree: a
 * {@code match}, 0 divergences. The pre-G3 behaviour (carry-only) would have left {@code scriptTxs
 * == 0} and {@code match == 0}.
 *
 * <p>The cost-model variant is variant A for the pre-Chang Alonzo (pv5) and Babbage (pv7) protocol
 * versions — {@link
 * com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate#forLanguageAndProtocol}'s
 * {@code pv < 9} arm — exercised here via the per-block protocol major threaded through {@link
 * Phase2GenesisSoak#checkBlock}. No deployed cost model is wired (the trivial script's tiny budget
 * passes under the variant-A/E default), so this isolates the soak-wiring (does the pre-Conway era
 * evaluate?) from the byte-exact-coefficient concern (covered by {@code
 * Regression_koios_exact_per_epoch_cost_model}).
 */
final class Regression_g3_preconway_phase2_eval {

  /** Alonzo's block arm in the {@code cardanoBlock} union (= 5). */
  private static final int ALONZO_ARM = Era.ALONZO.blockArm();

  /** Babbage's block arm in the {@code cardanoBlock} union (= 6). */
  private static final int BABBAGE_ARM = Era.BABBAGE.blockArm();

  /** Alonzo's first protocol major (pv5) — selects the V1 cost-model variant A (pre-Chang). */
  private static final int ALONZO_PV = 5;

  /** Babbage's first protocol major (pv7) — selects the V1/V2 cost-model variant A (pre-Chang). */
  private static final int BABBAGE_PV = 7;

  /**
   * A trivial V1/V2 SPEND validator: {@code (lam d (lam r (lam c (con integer 0))))} — ignores its
   * three args (datum, redeemer, context — the V1/V2 spend calling convention) and evaluates to a
   * constant, well within any declared budget. Flat-encoded to the on-chain wire form the soak's
   * decode path consumes (the same {@code UplcFlatEncoder ∘ UplcParser} move {@code
   * Regression_v1v2_per_block_pv_costmodel} uses).
   */
  private static WitnessSet.PlutusScript trivialSpendValidator(
      WitnessSet.PlutusScript.Language language) {
    byte[] flat =
        UplcFlatEncoder.encode(
            UplcParser.parse("(program 1.0.0 (lam d (lam r (lam c (con integer 0)))))"));
    return new WitnessSet.PlutusScript(
        language, new com.zw3rk.bean.cbor.CborWriter().writeBytes(flat).toByteArray());
  }

  /** A SPEND redeemer with a generous declared budget — the trivial script costs near-nothing. */
  private static WitnessSet.Redeemer spendRedeemer() {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND,
        0,
        new byte[] {0x00}, // the spending datum (V1/V2 spend = 3 args)
        new byte[] {0x00},
        100_000_000, // declared exUnitsMem
        100_000_000); // declared exUnitsSteps (cpu)
  }

  /** A witness set carrying a V1 validator + one SPEND redeemer. */
  private static WitnessSet v1WitnessSet(WitnessSet.PlutusScript validator) {
    return new WitnessSet(
        List.of(), // vkey
        List.of(), // native
        List.of(validator), // plutusV1
        List.of(), // plutusV2
        List.of(), // plutusV3
        List.of(), // datums
        List.of(spendRedeemer()));
  }

  /** A witness set carrying a V2 validator + one SPEND redeemer. */
  private static WitnessSet v2WitnessSet(WitnessSet.PlutusScript validator) {
    return new WitnessSet(
        List.of(), // vkey
        List.of(), // native
        List.of(), // plutusV1
        List.of(validator), // plutusV2
        List.of(), // plutusV3
        List.of(), // datums
        List.of(spendRedeemer()));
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

  /** A one-tx block spending {@code input}, marked {@code is_valid=true}. */
  private static ConwayBlockBody scriptBlock(byte[] txId, Transaction.Input input, WitnessSet ws) {
    Transaction tx =
        new Transaction(
            txId,
            List.of(input),
            List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(1_000_000))),
            0);
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, new byte[10], ws, new byte[10], null, /* valid */ true)));
  }

  @Test
  void alonzoV1ScriptIsEvaluatedNotSkipped() {
    // No cost-model source wired (the trivial script passes under the default model); the per-block
    // PV (Alonzo pv5) selects V1 cost-model variant A. The Alonzo arm MUST reach the phase-2 check.
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    WitnessSet.PlutusScript validator = trivialSpendValidator(WitnessSet.PlutusScript.Language.V1);
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {41}), 0);
    seedScriptLockedInput(soak, in, validator);

    ConwayBlockBody body =
        scriptBlock(Blake2b.hash256(new byte[] {42}), in, v1WitnessSet(validator));
    soak.checkBlock(body, null, ALONZO_PV, ALONZO_ARM);

    assertEquals(1, soak.alonzoBlocks(), "the Alonzo block was phase-2-observed (G3)");
    assertEquals(1, soak.phase2Blocks(), "one phase-2 block total");
    assertEquals(1, soak.phase2ScriptTxs(), "the Alonzo V1 script tx was EVALUATED, not skipped");
    assertEquals(1, soak.redeemersEvaluated(), "one V1 redeemer evaluated");
    assertEquals(1, soak.matched(), "the V1 validator succeeds; chain is_valid=true ⇒ match");
    assertEquals(0, soak.dangerous(), "no dangerous divergence");
    assertEquals(0, soak.safeDirection(), "no safe-direction divergence");
    assertEquals(0, soak.threw(), "no evaluation threw");
    assertEquals(0, soak.conwayBlocks(), "no Conway block in this fixture");
    assertEquals(0, soak.babbageBlocks(), "no Babbage block in this fixture");
  }

  @Test
  void babbageV2ScriptIsEvaluatedNotSkipped() {
    // The Babbage arm MUST reach the phase-2 check; the per-block PV (Babbage pv7) selects V2
    // cost-model variant A (pre-Chang). PlutusV2 first appears in Babbage.
    Phase2GenesisSoak soak = new Phase2GenesisSoak(null, null, 0);
    WitnessSet.PlutusScript validator = trivialSpendValidator(WitnessSet.PlutusScript.Language.V2);
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {51}), 0);
    seedScriptLockedInput(soak, in, validator);

    ConwayBlockBody body =
        scriptBlock(Blake2b.hash256(new byte[] {52}), in, v2WitnessSet(validator));
    soak.checkBlock(body, null, BABBAGE_PV, BABBAGE_ARM);

    assertEquals(1, soak.babbageBlocks(), "the Babbage block was phase-2-observed (G3)");
    assertEquals(1, soak.phase2Blocks(), "one phase-2 block total");
    assertEquals(1, soak.phase2ScriptTxs(), "the Babbage V2 script tx was EVALUATED, not skipped");
    assertEquals(1, soak.redeemersEvaluated(), "one V2 redeemer evaluated");
    assertEquals(1, soak.matched(), "the V2 validator succeeds; chain is_valid=true ⇒ match");
    assertEquals(0, soak.dangerous(), "no dangerous divergence");
    assertEquals(0, soak.safeDirection(), "no safe-direction divergence");
    assertEquals(0, soak.threw(), "no evaluation threw");
    assertEquals(0, soak.alonzoBlocks(), "no Alonzo block in this fixture");
  }

  @Test
  void preConwayEraConstantsAreTheExpectedArms() {
    // Pin the era↔arm mapping the soak dispatches on (it routes arms 5/6/7 to the phase-2 check):
    // a regression against a future Era reshuffle that would silently stop evaluating a phase-2
    // era.
    assertEquals(5, Era.ALONZO.blockArm(), "Alonzo is cardanoBlock arm 5");
    assertEquals(6, Era.BABBAGE.blockArm(), "Babbage is cardanoBlock arm 6");
    assertEquals(7, Era.CONWAY.blockArm(), "Conway is cardanoBlock arm 7");
    assertTrue(
        ALONZO_PV < 9 && BABBAGE_PV < 9, "Alonzo/Babbage PVs are pre-Chang ⇒ V1/V2 variant A");
  }
}
