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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for ADR-0027 Incr 2.5 (the from-genesis phase-2 soak per-epoch {@code cost_models}):
 * the G2 soak seeded <b>one static</b> V3 cost model and applied it to every Conway block, so
 * script txs at earlier epochs diverged (safe-direction) when {@code cost_models} had a different
 * value at their epoch (Conway PV9→PV10→PV11 + governance {@code ParameterChange}). The fix: track
 * {@code cost_models} per epoch (the governance state machine the live follow uses), so a block is
 * phase-2'd against the cost model active <em>at its epoch</em> — old model pre-boundary, new model
 * post-boundary.
 *
 * <p>Two halves of the same property:
 *
 * <ol>
 *   <li><b>The soak selects per epoch.</b> A {@link Phase2GenesisSoak} with a {@code cost_models}
 *       ParameterChange enacted at the epoch-0→1 boundary (model A for epoch 0, model B for epoch
 *       1): a Conway block at a pre-boundary slot is evaluated against model A, one at a
 *       post-boundary slot against model B. Asserts {@code paramsForBlock(slot)} — the single point
 *       the soak selects the cost model — picks the right model per epoch, and that the per-epoch
 *       path reaches {@code Phase2Validator} (no throw, verdict matches the trivial validator's
 *       success).
 *   <li><b>The per-epoch source re-parses an enacted change.</b> {@link Phase2CostModelTracker}'s
 *       served pparams, with a {@code cost_models} ParameterChange applied exactly as the recurring
 *       enactment applies it ({@link Enact#applyParameterChange}, key 18 → array idx 15), re-parse
 *       (via {@link SnapshotLoader#protocolParamsFromArray}) to the <em>new</em> V3 cost vector —
 *       so the model the soak selects post-boundary genuinely reflects the enacted change.
 * </ol>
 */
final class Regression_from_genesis_phase2_per_epoch_cost_model {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  /**
   * A V3 cost vector with every parameter {@code v} (233 params; values are just a marker here).
   */
  private static long[] flatV3(long v) {
    long[] a = new long[233];
    Arrays.fill(a, v);
    return a;
  }

  /**
   * A ProtocolParams carrying only a distinguishing V3 {@code cost_models} (the rest unused here).
   */
  private static ProtocolParams paramsWithV3(long[] v3) {
    CostModels cm = new CostModels(java.util.Map.of(CostModels.PLUTUS_V3, v3));
    return new ProtocolParams(
        44,
        155_381,
        0,
        0,
        16_384,
        4_310,
        com.zw3rk.bean.ledger.conway.Ratio.ZERO,
        150,
        5_000,
        3,
        14_000_000,
        10_000_000_000L,
        100_000_000_000L,
        cm);
  }

  // ── fixtures: a trivial V3 validator + a script-locked spend (mirrors Phase2GenesisSoakTest) ──

  private static WitnessSet.PlutusScript trivialV3Validator() {
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, java.util.HexFormat.of().parseHex("010100248001"));
  }

  private static WitnessSet plutusWitnessSet(WitnessSet.PlutusScript validator) {
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND,
            0,
            new byte[0],
            new byte[] {0x00},
            100_000_000,
            100_000_000);
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(validator),
        List.of(),
        List.of(redeemer));
  }

  /**
   * A one-tx Conway block whose tx spends the script-locked input the test seeds (via {@link
   * #seedScriptInput}), so the SPEND redeemer's validator resolves from the carried UTxO — mirrors
   * {@code Phase2GenesisSoakTest}'s positive fixture.
   */
  private static ConwayBlockBody scriptBlock(byte[] seed, WitnessSet.PlutusScript validator) {
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {seed[0]}), 0);
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {seed[1]}),
            List.of(in),
            List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(1_000_000))),
            0);
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, new byte[10], plutusWitnessSet(validator), new byte[10], null, true)));
  }

  @Test
  void soakSelectsTheCostModelActiveAtEachBlocksEpoch() {
    // Model A is the cost model active in epoch 0 (pre-boundary); model B in epoch 1 (post-boundary
    // — the enacted cost_models change). Wire a deterministic per-epoch lookup so the regression
    // asserts the SELECTION the soak makes per epoch, without driving a full from-genesis
    // enactment.
    ProtocolParams modelA = paramsWithV3(flatV3(100_788)); // the deployed V3 model (epoch 0)
    ProtocolParams modelB = paramsWithV3(flatV3(200_000)); // the enacted-change V3 model (epoch 1)
    Phase2GenesisSoak.PerEpochCostModel perEpoch =
        slot -> PREVIEW.epochOf(slot) == 0 ? modelA : modelB;

    Phase2GenesisSoak soak =
        new Phase2GenesisSoak(
            /* static fallback */ modelA, /* tracker */ null, perEpoch, /* slotTime */ null, 0);

    long preBoundarySlot = PREVIEW.firstSlotOf(0) + 10; // epoch 0
    long postBoundarySlot = PREVIEW.firstSlotOf(1) + 10; // epoch 1 (across the boundary)
    assertEquals(0L, PREVIEW.epochOf(preBoundarySlot), "fixture: pre-boundary slot is in epoch 0");
    assertEquals(
        1L, PREVIEW.epochOf(postBoundarySlot), "fixture: post-boundary slot is in epoch 1");

    // The headline: the soak selects model A for the pre-boundary epoch and model B for the
    // post-boundary epoch — the single point (paramsForBlock) at which the cost model is chosen.
    assertSame(
        modelA,
        soak.paramsForBlock(preBoundarySlot),
        "pre-boundary block phase-2'd against the OLD (epoch-0) cost model");
    assertSame(
        modelB,
        soak.paramsForBlock(postBoundarySlot),
        "post-boundary block phase-2'd against the NEW (epoch-1) cost model");
    assertSame(
        modelA, soak.paramsForBlock(-1), "no slot ⇒ the static fallback (here also model A)");

    // And the selected model reaches Phase2Validator: drive a script-bearing Conway block at each
    // slot (checkConwayBlockAtSlot uses paramsForBlock(slot) exactly as observeChunk does). The
    // trivial validator succeeds under either V3 model, so both match the chain's is_valid=true —
    // proving the per-epoch path evaluates cleanly (no throw) end-to-end.
    WitnessSet.PlutusScript validator = trivialV3Validator();
    seedScriptInput(soak, new byte[] {1}, validator);
    seedScriptInput(soak, new byte[] {3}, validator);
    soak.checkConwayBlockAtSlot(scriptBlock(new byte[] {1, 2}, validator), preBoundarySlot);
    soak.checkConwayBlockAtSlot(scriptBlock(new byte[] {3, 4}, validator), postBoundarySlot);

    assertEquals(2, soak.conwayScriptTxs(), "both script-bearing blocks evaluated");
    assertEquals(2, soak.matched(), "the trivial validator succeeds under both per-epoch models");
    assertEquals(0, soak.dangerous(), "no dangerous divergence");
    assertEquals(0, soak.threw(), "the per-epoch cost model reached Phase2Validator (no throw)");
  }

  /**
   * Seed the soak's carried UTxO with the script-locked 2-ada input the {@link #scriptBlock}
   * spends.
   */
  private static void seedScriptInput(
      Phase2GenesisSoak soak, byte[] seed, WitnessSet.PlutusScript validator) {
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50; // enterprise, script-payment, testnet → payment credential = script hash
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);
    soak.seed(
        new Transaction.Input(Blake2b.hash256(new byte[] {seed[0]}), 0),
        LedgerValidator.entryOf(
            new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))));
  }

  @Test
  void perEpochSourceReparsesAnEnactedCostModelsChange() {
    // The per-epoch SOURCE: the deployed-Conway base carrying the conway-genesis V3 cost model,
    // then
    // the post-boundary served pparams = that base with a cost_models ParameterChange applied
    // EXACTLY
    // as the recurring enactment applies it (Enact.applyParameterChange, key 18 → array idx 15).
    // Re-parsing both (SnapshotLoader.protocolParamsFromArray, the same call the soak's tracker
    // makes) must yield the OLD V3 vector before and the NEW V3 vector after — so the model the
    // soak
    // selects post-boundary genuinely reflects the enacted change.
    String conwayGenesis = "{ \"plutusV3CostModel\": [" + costVectorJson(flatV3(100_788)) + "] }";

    byte[] baseArray = Phase2CostModelTracker.baseWithV3CostModel(conwayGenesis, null);
    ProtocolParams before = SnapshotLoader.protocolParamsFromArray(baseArray);
    long[] oldV3 = before.costModels().forLanguage(CostModels.PLUTUS_V3).orElseThrow();
    assertArrayEquals(flatV3(100_788), oldV3, "the base carries the conway-genesis V3 cost model");

    // The enacted change: a protocol_param_update { 18: { 2: [newV3...] } }.
    long[] newV3 = flatV3(200_000);
    byte[] costModelsCbor =
        Phase2CostModelTracker.encodeCostModels(
            new CostModels(java.util.Map.of(CostModels.PLUTUS_V3, newV3)));
    byte[] ppUpdate =
        new CborWriter().writeMapHeader(1).writeUInt(18).writeEncoded(costModelsCbor).toByteArray();
    byte[] afterArray = Enact.applyParameterChange(baseArray, ppUpdate);

    ProtocolParams after = SnapshotLoader.protocolParamsFromArray(afterArray);
    long[] enactedV3 = after.costModels().forLanguage(CostModels.PLUTUS_V3).orElseThrow();
    assertArrayEquals(newV3, enactedV3, "the served pparams re-parse to the ENACTED V3 cost model");
    assertFalse(
        Arrays.equals(oldV3, enactedV3),
        "the per-epoch source distinguishes the old and the enacted cost model");
    assertTrue(
        oldV3.length == enactedV3.length, "the V3 vector length is preserved across the change");
  }

  /** Render a {@code long[]} as a JSON array body (no brackets) for the conway-genesis fixture. */
  private static String costVectorJson(long[] v) {
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < v.length; i++) {
      if (i > 0) {
        sb.append(',');
      }
      sb.append(v[i]);
    }
    return sb.toString();
  }
}
