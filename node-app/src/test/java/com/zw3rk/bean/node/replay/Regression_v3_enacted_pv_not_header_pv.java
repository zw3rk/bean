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

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for the from-genesis phase-2 soak's V3 budget over-count (ADR-0027 G4 — Part 2): the
 * soak must cost each Conway block under the <b>enacted</b> protocol version for its epoch, NOT the
 * version the block <em>header</em> advertises.
 *
 * <p>A block-producer advertises a protocol-version upgrade in its header <b>before</b> consensus
 * enacts it, so across a hard-fork window the header PV runs <em>ahead</em> of the enacted PV
 * (proven on preprod: a header advertising {@code 10} was validated by the node under enacted
 * {@code 9}; around the e294 vanRossem boundary a header may advertise {@code 11} while the enacted
 * PV is still {@code 10}). The ledger costs scripts under the <b>enacted</b> version, so a
 * pre-vanRossem PlutusV3 division script in the HF window must be costed under variant C (the
 * enacted PV10), not variant E (the header's advertised PV11). Pre-fix the soak sourced the PV from
 * the header → such a script was costed under E → it over-budgeted → a safe-direction divergence
 * (the V3-CERT class, e.g. preprod tx {@code d4fb0cf2…}).
 *
 * <p>Verified enacted-PV boundaries from koios {@code epoch_params._epoch_no=N .protocol_major}
 * (which reports the enacted major per epoch): preprod PV9 = epochs 163–180, PV10 = 181–293, PV11 =
 * 294+ (epochs ≤162 are Babbage, PV8). NOTE these PV boundaries (e181, e294) do NOT align with the
 * {@code cost_models} RLE change points (e180, e289), so the enacted PV needs its own boundaries.
 */
final class Regression_v3_enacted_pv_not_header_pv {

  private static final EpochSchedule PREPROD = EpochSchedule.forNetwork("preprod");

  // ── 1. the koios-verified enacted-PV schedule ──────────────────────────────

  @Test
  void preprodEnactedPvBoundariesMatchKoios() {
    EnactedProtocolVersion pv = EnactedProtocolVersion.forNetwork("preprod");
    // Babbage (pre-Conway): epochs ≤162 are PV8.
    assertEquals(8, pv.forEpoch(162), "e162 (Babbage) enacted PV8");
    // Chang HF enacted (Conway PV9): epochs 163–180.
    assertEquals(9, pv.forEpoch(163), "e163 (Chang) enacted PV9");
    assertEquals(9, pv.forEpoch(180), "e180 (last PV9) enacted PV9");
    // intra-Conway PV10: epochs 181–293.
    assertEquals(10, pv.forEpoch(181), "e181 (first PV10) enacted PV10");
    assertEquals(10, pv.forEpoch(293), "e293 (last PV10) enacted PV10");
    // vanRossem HF enacted (PV11): epochs 294+.
    assertEquals(11, pv.forEpoch(294), "e294 (vanRossem) enacted PV11");
    assertEquals(11, pv.forEpoch(400), "e400 (later) enacted PV11");
  }

  @Test
  void enactedPvBySlotUsesTheNetworkEpochSchedule() {
    EnactedProtocolVersion pv = EnactedProtocolVersion.forNetwork("preprod");
    // A slot in e293 (the last PV10 epoch) resolves to PV10; the first slot of e294 to PV11.
    assertEquals(10, pv.forSlot(PREPROD.firstSlotOf(293)), "a slot in e293 ⇒ enacted PV10");
    assertEquals(11, pv.forSlot(PREPROD.firstSlotOf(294)), "the first slot of e294 ⇒ enacted PV11");
  }

  @Test
  void onlyPreprodPreviewAndMainnetAreVendored() {
    assertEquals(
        null,
        EnactedProtocolVersion.forNetwork("leios"),
        "no leios table (--phase2 is refused there)");
    assertEquals(null, EnactedProtocolVersion.forNetwork(null), "no table without a network");
  }

  // ── 2. the soak prefers the enacted PV over the header's advertised PV ──────

  @Test
  void soakUsesEnactedPvNotHeaderPvWhenWired() {
    // The hard-fork window: a header advertising pv11 at a slot whose epoch's ENACTED pv is 10.
    long e293Slot = PREPROD.firstSlotOf(293) + 10; // enacted PV10
    EnactedProtocolVersion enacted = EnactedProtocolVersion.forNetwork("preprod");
    Phase2GenesisSoak withEnacted =
        new Phase2GenesisSoak(
            null, slot -> null, enacted::forSlot, /* slotTime */ null, 0, /* parallelism */ 0);
    // The header ADVERTISES pv11, but the enacted source must win → variant-C-selecting pv10.
    assertEquals(
        10,
        withEnacted.protocolMajorFor(e293Slot, /* headerProtocolMajor */ 11),
        "the enacted PV (10) wins over the header's advertised PV (11) in the HF window");

    // With NO enacted-PV source the soak falls back to the header PV (the pre-G4 behaviour).
    Phase2GenesisSoak headerOnly =
        new Phase2GenesisSoak(null, slot -> null, (Phase2GenesisSoak.EnactedPv) null, null, 0, 0);
    assertEquals(
        11,
        headerOnly.protocolMajorFor(e293Slot, /* headerProtocolMajor */ 11),
        "without an enacted-PV source the header PV is used");
  }

  // ── 3. end-to-end: the V3 division tx flips from safe-direction to match ────

  // A V3 SPEND validator that ignores its single ScriptContext arg and divides a 1-word dividend by
  // a many-word divisor — BELOW the diagonal, where variant C (const_above_diagonal, the constant)
  // and variant E (above_and_below_diagonal, the quadratic) diverge. Same construction as the V2
  // B↔D regression, but PlutusV3 + 1-arg; the quotient is discarded so the script ends in unit, as
  // a V3 script must (X54).
  private static final String HUGE_DIVISOR =
      "987654321098765432109876543210987654321098765432109876543210"
          + "987654321098765432109876543210987654321098765432109876543210";
  private static final String V3_DIV_SPEND =
      "(program 1.1.0 (lam c [ (lam q (con unit ())) [ [ (builtin divideInteger) (con integer 3) ]"
          + " (con integer "
          + HUGE_DIVISOR
          + ") ] ]))";

  @Test
  void v3DivisionTxMatchesUnderEnactedPv10ButSafeDirectsUnderHeaderPv11() {
    // The deployed V3 cost model (variant-C coefficients fold onto whichever template the PV picks;
    // C and E carry the identical leaf names). Declared budget: fits variant C (enacted pv10), not
    // variant E (header pv11) — exactly the over-count regime.
    long[] deployedV3 =
        CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V3, CostModelTemplate.VARIANT_C);
    ProtocolParams model = paramsWithV3(deployedV3);

    // The byte-exact applied phase-2 budgets at each variant — pinned from the production path.
    long underC = appliedV3DivideBudgetCpu(model, /* pv */ 10);
    long underE = appliedV3DivideBudgetCpu(model, /* pv */ 11);
    org.junit.jupiter.api.Assertions.assertTrue(
        underC < underE, "variant C (pv10) is cheaper than variant E (pv11) below the diagonal");

    // A declared cpu that fits C and NOT E (between the two applied costs).
    long declaredCpu = underC;
    long declaredMem = appliedV3DivideBudgetMem(model);

    long e293Slot = PREPROD.firstSlotOf(293) + 10; // enacted PV10, header advertises pv11
    EnactedProtocolVersion enacted = EnactedProtocolVersion.forNetwork("preprod");

    // The PV the soak resolves for this block: enacted (10) when wired, header (11) otherwise.
    Phase2GenesisSoak enactedSoak = soakWithV3(model, enacted::forSlot);
    int enactedMajor = enactedSoak.protocolMajorFor(e293Slot, /* header */ 11);
    assertEquals(10, enactedMajor, "the soak resolves the enacted PV10");
    seedScriptInput(enactedSoak, new byte[] {1});
    enactedSoak.checkConwayBlockAtSlot(
        scriptBlock(new byte[] {1, 2}, declaredCpu, declaredMem), e293Slot, enactedMajor);
    assertEquals(1, enactedSoak.matched(), "at the enacted PV10 (variant C) the division is VALID");
    assertEquals(0, enactedSoak.safeDirection(), "no divergence under the enacted PV");
    assertEquals(0, enactedSoak.dangerous(), "no dangerous divergence");

    // The pre-fix path: the header PV (11 → variant E) over-budgets the SAME declared exUnits ⇒
    // bean INVALID where the chain accepted = the safe-direction divergence the fix removes.
    Phase2GenesisSoak headerSoak = soakWithV3(model, null);
    int headerMajor = headerSoak.protocolMajorFor(e293Slot, /* header */ 11);
    assertEquals(11, headerMajor, "without enacted-PV the soak uses the header PV11");
    seedScriptInput(headerSoak, new byte[] {1});
    headerSoak.checkConwayBlockAtSlot(
        scriptBlock(new byte[] {1, 2}, declaredCpu, declaredMem), e293Slot, headerMajor);
    assertEquals(
        1,
        headerSoak.safeDirection(),
        "under the header PV11 (variant E) the division over-budgets ⇒ safe-direction (the"
            + " residual)");
    assertEquals(0, headerSoak.matched(), "verdicts disagree under the wrong PV");
    assertEquals(0, headerSoak.dangerous(), "still 0 dangerous — the safety property holds");
  }

  // ── fixtures ───────────────────────────────────────────────────────────────

  private static WitnessSet.PlutusScript v3DivideValidator() {
    byte[] flat = UplcFlatEncoder.encode(UplcParser.parse(V3_DIV_SPEND));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new com.zw3rk.bean.cbor.CborWriter().writeBytes(flat).toByteArray());
  }

  /**
   * A soak wired with the deployed V3 model as its per-epoch source + an optional enacted-PV src.
   */
  private static Phase2GenesisSoak soakWithV3(
      ProtocolParams model, Phase2GenesisSoak.EnactedPv enactedPv) {
    return new Phase2GenesisSoak(model, slot -> model, enactedPv, null, 0, 0);
  }

  /**
   * The applied V3 division phase-2 cpu budget at {@code pv}, with a huge ceiling (never exhaust).
   */
  private static long appliedV3DivideBudgetCpu(ProtocolParams model, int pv) {
    return appliedV3DivideBudget(model, pv).cpu();
  }

  private static long appliedV3DivideBudgetMem(ProtocolParams model) {
    return appliedV3DivideBudget(model, 10).memory();
  }

  private static com.zw3rk.bean.plutus.uplc.ExBudget appliedV3DivideBudget(
      ProtocolParams model, int pv) {
    WitnessSet.PlutusScript validator = v3DivideValidator();
    Transaction.Input in = new Transaction.Input(Blake2b.hash256(new byte[] {1}), 0);
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50;
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);
    java.util.Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> utxo =
        new java.util.HashMap<>();
    utxo.put(
        in,
        LedgerValidator.entryOf(
            new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))));
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {2}),
            List.of(in),
            List.of(new Transaction.Output(new byte[29], Transaction.Value.ada(1_000_000))),
            0);
    WitnessSet ws = plutusWitnessSet(validator, 100_000_000_000L, 100_000_000_000L);
    com.zw3rk.bean.ledger.conway.Phase2Validator.Result r =
        com.zw3rk.bean.ledger.conway.Phase2Validator.evaluateScripts(
            tx, ws, model, utxo, null, pv);
    org.junit.jupiter.api.Assertions.assertTrue(
        r.valid(), "the V3 division script evaluates VALID within the huge ceiling at pv=" + pv);
    return r.budgetUsed();
  }

  private static ProtocolParams paramsWithV3(long[] v3) {
    CostModels cm = new CostModels(java.util.Map.of(CostModels.PLUTUS_V3, v3));
    return new ProtocolParams(
        44,
        155_381,
        0,
        0,
        16_384,
        4_310,
        Ratio.ZERO,
        150,
        5_000,
        3,
        14_000_000,
        10_000_000_000L,
        100_000_000_000L,
        cm);
  }

  private static ConwayBlockBody scriptBlock(byte[] seed, long cpu, long mem) {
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
                tx,
                new byte[10],
                plutusWitnessSet(v3DivideValidator(), cpu, mem),
                new byte[10],
                null,
                true)));
  }

  private static WitnessSet plutusWitnessSet(
      WitnessSet.PlutusScript validator, long cpu, long mem) {
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND, 0, null, new byte[] {0x00}, mem, cpu);
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(validator),
        List.of(),
        List.of(redeemer));
  }

  private static void seedScriptInput(Phase2GenesisSoak soak, byte[] seed) {
    WitnessSet.PlutusScript validator = v3DivideValidator();
    byte[] scriptAddr = new byte[29];
    scriptAddr[0] = 0x50;
    System.arraycopy(validator.scriptHash(), 0, scriptAddr, 1, 28);
    soak.seed(
        new Transaction.Input(Blake2b.hash256(new byte[] {seed[0]}), 0),
        LedgerValidator.entryOf(
            new Transaction.Output(scriptAddr, Transaction.Value.ada(2_000_000))));
  }
}
