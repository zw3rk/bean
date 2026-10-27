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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.NdcWellFormedFixture.V3;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.PlutusRules;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NDC-2 (vectors 00151, 00256, 00257, 00258, 00283): UTXOW's {@code validateScriptsWellFormed} is a
 * PHASE-1 rule. cardano-ledger {@code a8202cd7f3} {@code Babbage/Rules/Utxow.hs:249-290} (run at
 * {@code :394}; {@code cardano-ledger-conway-1.22.1.0} {@code :253-277}, {@code :378}) refuses a
 * transaction whose witness-set scripts ({@code MalformedScriptWitnesses}, Sum 16) or output and
 * collateral-return reference scripts ({@code MalformedReferenceScripts}, Sum 17) do not {@code
 * deserialiseScript}. It sits above UTXOS, where {@code is_valid} splits, so it binds on both arms.
 *
 * <p>Before: bean decoded scripts only inside phase 2, so a malformed witness script surfaced as
 * the phase-2 {@code ValidationTagMismatch}, a redeemer-less transaction with a malformed output
 * scriptRef was ADMITTED (and forged: a block every stock node refuses), and a followed block was
 * never judged. Admission now enforces; the block path counts through {@link
 * MonitoredRule#SCRIPT_WELL_FORMED} and rejects only when that rule is enforced.
 */
final class Regression_ndc2_malformed_scripts_are_phase1 {

  private static final long COIN = 5_000_000L;

  private static Transaction.Input input(int fill) {
    return Phase2AdmitFixture.input(fill, 0);
  }

  private static Transaction.Input collateral() {
    return Phase2AdmitFixture.input(0xCC, 7);
  }

  // ---- admission (Mempool): enforced ---------------------------------------------------------

  private static Mempool mempoolOver(Map<Transaction.Input, UtxoEntry> utxo) {
    return Phase2AdmitFixture.mempool(utxo);
  }

  @Test
  @DisplayName("(a+) a malformed V3 witness script with a redeemer is MalformedScriptWitnesses")
  void aMalformedWitnessScriptIsPhaseOne() {
    WitnessSet.PlutusScript bad = NdcWellFormedFixture.truncated(V3, 0);
    Transaction.Input in = input(0x21);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, Phase2AdmitFixture.scriptLocked(bad, COIN));
    utxo.put(collateral(), UtxoEntry.ofCoin(COIN));
    Mempool mempool = mempoolOver(utxo);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(
                Phase2AdmitFixture.plutusTx(in, collateral(), COIN, bad, 1_000_000L, 1_000_000L)));
    ConwayApplyTxErr.MalformedScripts err =
        assertInstanceOf(
            ConwayApplyTxErr.MalformedScripts.class, rejected.structured().orElseThrow());
    assertEquals(1, err.scriptHashes().size());
    assertArrayEquals(bad.scriptHash(), err.scriptHashes().get(0));
    assertEquals(0, mempool.size());
  }

  @Test
  @DisplayName("(d-) the same shape with a well-formed script is still admitted")
  void aWellFormedWitnessScriptIsAdmitted() {
    WitnessSet.PlutusScript good = Phase2AdmitFixture.v3(Phase2AdmitFixture.PASS);
    Transaction.Input in = input(0x22);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, Phase2AdmitFixture.scriptLocked(good, COIN));
    utxo.put(collateral(), UtxoEntry.ofCoin(COIN));
    Mempool mempool = mempoolOver(utxo);
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(
            Phase2AdmitFixture.plutusTx(in, collateral(), COIN, good, 1_000_000L, 1_000_000L)));
    assertEquals(1, mempool.size());
  }

  @Test
  @DisplayName("(b+) a redeemer-less tx whose output carries a malformed V3 scriptRef is refused")
  void aMalformedOutputReferenceScriptIsRefusedWithoutAnyRedeemer() {
    WitnessSet.PlutusScript bad = NdcWellFormedFixture.truncated(V3, 0);
    Transaction.Input in = input(0x23);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(COIN));
    Mempool mempool = mempoolOver(utxo);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(NdcWellFormedFixture.transfer(in, COIN, bad, null, null)));
    ConwayApplyTxErr.MalformedReferenceScripts err =
        assertInstanceOf(
            ConwayApplyTxErr.MalformedReferenceScripts.class, rejected.structured().orElseThrow());
    assertArrayEquals(bad.scriptHash(), err.scriptHashes().get(0));
    assertEquals(0, mempool.size());
  }

  @Test
  @DisplayName("(d-) the same redeemer-less shape with a well-formed scriptRef is admitted")
  void aWellFormedOutputReferenceScriptIsAdmitted() {
    Transaction.Input in = input(0x24);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(COIN));
    Mempool mempool = mempoolOver(utxo);
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(
            NdcWellFormedFixture.transfer(in, COIN, NdcWellFormedFixture.good(V3), null, null)));
  }

  @Test
  @DisplayName("(c+) a malformed collateral-return scriptRef is refused")
  void aMalformedCollateralReturnReferenceScriptIsRefused() {
    WitnessSet.PlutusScript bad = NdcWellFormedFixture.truncated(V3, 2);
    Transaction.Input in = input(0x25);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(COIN));
    utxo.put(collateral(), UtxoEntry.ofCoin(COIN));
    Mempool mempool = mempoolOver(utxo);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(NdcWellFormedFixture.transfer(in, COIN, null, collateral(), bad)));
    assertInstanceOf(
        ConwayApplyTxErr.MalformedReferenceScripts.class, rejected.structured().orElseThrow());
  }

  @Test
  @DisplayName("(d-) a well-formed collateral-return scriptRef is admitted")
  void aWellFormedCollateralReturnReferenceScriptIsAdmitted() {
    Transaction.Input in = input(0x26);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(COIN));
    utxo.put(collateral(), UtxoEntry.ofCoin(COIN));
    Mempool mempool = mempoolOver(utxo);
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(
            NdcWellFormedFixture.transfer(
                in, COIN, null, collateral(), NdcWellFormedFixture.good(V3))));
  }

  // ---- block path (LedgerValidator.applyBlockTransaction): counted, enforced on request -------

  private static LedgerValidator blockValidator(Map<Transaction.Input, UtxoEntry> utxo) {
    LedgerValidator v = new LedgerValidator(utxo, Phase2AdmitFixture.FREE);
    v.setProtocolMajor(10);
    return v;
  }

  /** A transfer of {@code in}'s whole coin with one output (optionally carrying a scriptRef). */
  private static Transaction transfer(
      int fill, WitnessSet.PlutusScript outputReference, boolean withCollateral) {
    Transaction.Input spent = input(fill);
    Transaction.Output out =
        new Transaction.Output(
            NdcWellFormedFixture.filled(29, 0x61), Transaction.Value.ada(COIN), 0, outputReference);
    Transaction.Collateral collateral =
        withCollateral
            ? new Transaction.Collateral(List.of(collateral()), null, 0)
            : Transaction.Collateral.NONE;
    return new Transaction(
        NdcWellFormedFixture.filled(32, 0x40 + fill),
        List.of(spent),
        List.of(out),
        0,
        0,
        0,
        Certificates.NONE,
        collateral);
  }

  private static Map<Transaction.Input, UtxoEntry> utxoFor(Transaction tx) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(tx.inputs().get(0), UtxoEntry.ofCoin(COIN));
    utxo.put(collateral(), UtxoEntry.ofCoin(COIN));
    return utxo;
  }

  private static WitnessSet witnessSet(WitnessSet.PlutusScript... v3) {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(v3), List.of(), List.of());
  }

  /** The UTxO of {@link #transfer} with {@code script} locking the spent input. */
  private static Map<Transaction.Input, UtxoEntry> scriptLockedUtxoFor(
      Transaction tx, WitnessSet.PlutusScript script) {
    Map<Transaction.Input, UtxoEntry> utxo = utxoFor(tx);
    utxo.put(tx.inputs().get(0), Phase2AdmitFixture.scriptLocked(script, COIN));
    return utxo;
  }

  /** The witness set of a script spend: {@code script} and one SPEND redeemer for input 0. */
  private static WitnessSet scriptSpend(WitnessSet.PlutusScript script) {
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.SPEND, 0, null, new byte[] {0x00}, 1_000_000L, 1_000_000L);
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(script), List.of(), List.of(redeemer));
  }

  private static ConwayBlockBody.BlockTransaction block(
      Transaction tx, WitnessSet witnessSet, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx,
        NdcWellFormedFixture.filled(20, 0),
        witnessSet,
        NdcWellFormedFixture.filled(10, 0),
        null,
        valid);
  }

  @Test
  @DisplayName(
      "(e) is_valid=false with a malformed witness script: applied as the chain says, counted")
  void theChainInvalidArmCountsAMalformedWitnessScript() {
    WitnessSet.PlutusScript bad = NdcWellFormedFixture.truncated(V3, 0);
    Transaction tx = transfer(0x31, null, true);
    LedgerValidator v = blockValidator(scriptLockedUtxoFor(tx, bad));
    // This test's intent is the count-only route: SCRIPT_WELL_FORMED is enforced by default.
    v.setBlockEnforce(MonitoredRule.SCRIPT_WELL_FORMED, false);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, scriptSpend(bad), false), 0L));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
    assertTrue(v.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED) >= 1);
    assertTrue(
        v.monitoredDivergenceDetails(MonitoredRule.SCRIPT_WELL_FORMED)
            .get(0)
            .contains("MalformedScriptWitnesses"));
    assertTrue(v.contains(tx.inputs().get(0)), "the regular input is not spent");
    assertFalse(v.contains(collateral()), "the collateral is consumed");
  }

  @Test
  @DisplayName("(f) the same block is refused with the structured error once the rule is enforced")
  void enforcingTheRuleRejectsTheChainInvalidArm() {
    WitnessSet.PlutusScript bad = NdcWellFormedFixture.truncated(V3, 0);
    Transaction tx = transfer(0x32, null, true);
    LedgerValidator v = blockValidator(scriptLockedUtxoFor(tx, bad));
    v.setBlockEnforce(MonitoredRule.SCRIPT_WELL_FORMED, true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(block(tx, scriptSpend(bad), false), 0L));
    assertInstanceOf(
        ConwayApplyTxErr.MalformedScripts.class, rejected.structuredError().orElseThrow());
    assertEquals(
        MonitoredRule.SCRIPT_WELL_FORMED.name(), v.lastEnforcedBlockRejectionCause().orElseThrow());
  }

  @Test
  @DisplayName("(g) is_valid=true with a malformed output scriptRef: counted, and applied")
  void theChainValidArmCountsAMalformedOutputReferenceScript() {
    Transaction tx = transfer(0x33, NdcWellFormedFixture.truncated(V3, 0), false);
    LedgerValidator v = blockValidator(utxoFor(tx));
    // This test's intent is the count-only route: SCRIPT_WELL_FORMED is enforced by default.
    v.setBlockEnforce(MonitoredRule.SCRIPT_WELL_FORMED, false);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, witnessSet(), true), 0L));
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
    assertTrue(
        v.monitoredDivergenceDetails(MonitoredRule.SCRIPT_WELL_FORMED)
            .get(0)
            .contains("MalformedReferenceScripts"));
  }

  @Test
  @DisplayName("(g') enforcing it rejects the chain-valid arm with Sum 17")
  void enforcingTheRuleRejectsTheChainValidArm() {
    Transaction tx = transfer(0x34, NdcWellFormedFixture.truncated(V3, 0), false);
    LedgerValidator v = blockValidator(utxoFor(tx));
    v.setBlockEnforce(MonitoredRule.SCRIPT_WELL_FORMED, true);
    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () -> v.applyBlockTransaction(block(tx, witnessSet(), true), 0L));
    assertInstanceOf(
        ConwayApplyTxErr.MalformedReferenceScripts.class, rejected.structuredError().orElseThrow());
  }

  @Test
  @DisplayName("(h) a well-formed transaction is judged and diverges nowhere")
  void aWellFormedTransactionIsJudgedWithoutDivergence() {
    Transaction tx = transfer(0x35, NdcWellFormedFixture.good(V3), false);
    LedgerValidator v = blockValidator(utxoFor(tx));
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, witnessSet(), true), 0L));
    assertEquals(1, v.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
  }

  @Test
  @DisplayName("(h') a transaction with no Plutus script is not a judgement")
  void aScriptFreeTransactionIsNotJudged() {
    Transaction tx = transfer(0x36, null, false);
    LedgerValidator v = blockValidator(utxoFor(tx));
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, witnessSet(), true), 0L));
    assertEquals(0, v.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED));
  }

  @Test
  @DisplayName("(i) a 1.2.0 V3 script at PV10 on the is_valid=false arm is NO divergence (phase 2)")
  void anUnavailablePlcVersionIsAPhaseTwoMatterNotAPhaseOneDivergence() {
    // Plutus Core 1.2.0 exists only in plutus 1.71 (PV12+); at PV10 mkTermToEvaluate fails it in
    // PHASE 2 (Eval.hs:311-316), which is exactly why a canonical is_valid=false block carries it.
    // If well-formedness called it malformed, enforcing the rule would reject that block.
    WitnessSet.PlutusScript script =
        NdcWellFormedFixture.script(
            V3, NdcWellFormedFixture.program(1, 2, 0, NdcWellFormedFixture.unit()));
    Transaction tx = transfer(0x37, null, true);
    LedgerValidator v = blockValidator(scriptLockedUtxoFor(tx, script));
    v.setBlockEnforce(MonitoredRule.SCRIPT_WELL_FORMED, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, scriptSpend(script), false), 0L));
    assertTrue(v.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED) >= 1);
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
  }

  // ---- the hierarchical seam (Dijkstra levels) ----------------------------------------------

  @Test
  @DisplayName("(j) requireInputsAndWitnesses enforces by default and counts when monitored")
  void theLevelSeamEnforcesAtAdmissionAndMonitorsOnABlock() {
    Transaction tx = transfer(0x38, NdcWellFormedFixture.truncated(V3, 0), false);

    LedgerValidator admission = blockValidator(utxoFor(tx));
    ValidationException rejected =
        assertThrows(
            ValidationException.class, () -> admission.requireInputsAndWitnesses(tx, witnessSet()));
    assertInstanceOf(
        ConwayApplyTxErr.MalformedReferenceScripts.class, rejected.structuredError().orElseThrow());

    LedgerValidator block = blockValidator(utxoFor(tx));
    block.setScriptWellFormedMonitored(true);
    // This test's intent is the count-only route: SCRIPT_WELL_FORMED is enforced by default.
    block.setBlockEnforce(MonitoredRule.SCRIPT_WELL_FORMED, false);
    assertDoesNotThrow(() -> block.requireInputsAndWitnesses(tx, witnessSet()));
    assertEquals(1, block.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
  }

  @Test
  @DisplayName("(k) applyTransaction enforces (the single-level admission seam)")
  void applyTransactionEnforces() {
    Transaction tx = transfer(0x39, NdcWellFormedFixture.truncated(V3, 0), false);
    LedgerValidator v = blockValidator(utxoFor(tx));
    assertThrows(ValidationException.class, () -> v.applyTransaction(tx, witnessSet()));
  }

  // ---- bean-only decode bounds are not admission refusals (review round 2) -------------------

  private static final BigInteger TWO_32_PLUS_1 = BigInteger.ONE.shiftLeft(32).add(BigInteger.ONE);

  @Test
  @DisplayName(
      "(l+) a version component above Integer.MAX_VALUE in an output scriptRef is ADMITTED")
  void aHugeVersionComponentIsNotARefusalAtAdmission() {
    // Upstream decodes the version as three unbounded Naturals and refuses an unavailable one in
    // mkTermToEvaluate only (Eval.hs:118-122: phase 2). A redeemer-less transaction never reaches
    // phase 2, so upstream admits it; bean used to refuse it as MalformedReferenceScripts.
    WitnessSet.PlutusScript script =
        NdcWellFormedFixture.script(
            V3,
            NdcWellFormedFixture.wrapped(
                NdcWellFormedFixture.flatUnitProgram(
                    TWO_32_PLUS_1, BigInteger.ZERO, BigInteger.ZERO)));
    Transaction.Input in = input(0x27);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(COIN));
    Mempool mempool = mempoolOver(utxo);
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(NdcWellFormedFixture.transfer(in, COIN, script, null, null)));
  }

  @Test
  @DisplayName("(l+) a de Bruijn index above Integer.MAX_VALUE in an output scriptRef is ADMITTED")
  void aHugeDeBruijnIndexIsNotARefusalAtAdmission() {
    WitnessSet.PlutusScript script =
        NdcWellFormedFixture.script(
            V3,
            NdcWellFormedFixture.wrapped(NdcWellFormedFixture.flatVariableProgram(TWO_32_PLUS_1)));
    Transaction.Input in = input(0x28);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(COIN));
    Mempool mempool = mempoolOver(utxo);
    assertInstanceOf(
        Mempool.Accepted.class,
        mempool.admit(NdcWellFormedFixture.transfer(in, COIN, script, null, null)));
  }

  @Test
  @DisplayName("(l-) a version wider than the AST does not excuse a truncated term: still refused")
  void aHugeVersionWithNoTermIsStillRefusedAtAdmission() {
    byte[] header =
        java.util.Arrays.copyOf(
            NdcWellFormedFixture.flatUnitProgram(TWO_32_PLUS_1, BigInteger.ZERO, BigInteger.ZERO),
            7);
    WitnessSet.PlutusScript script =
        NdcWellFormedFixture.script(V3, NdcWellFormedFixture.wrapped(header));
    Transaction.Input in = input(0x29);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, UtxoEntry.ofCoin(COIN));
    Mempool mempool = mempoolOver(utxo);
    Mempool.Rejected rejected =
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(NdcWellFormedFixture.transfer(in, COIN, script, null, null)));
    assertInstanceOf(
        ConwayApplyTxErr.MalformedReferenceScripts.class, rejected.structured().orElseThrow());
  }

  @Test
  @DisplayName("(g+) a huge-version script on a followed block is judged and is NO divergence")
  void aHugeVersionOnTheBlockPathIsNoDivergence() {
    // The block path's false-divergence class: count a script upstream accepted and, once the rule
    // is flipped, reject the canonical block.
    WitnessSet.PlutusScript script =
        NdcWellFormedFixture.script(
            V3,
            NdcWellFormedFixture.wrapped(
                NdcWellFormedFixture.flatUnitProgram(
                    TWO_32_PLUS_1, BigInteger.ZERO, BigInteger.ZERO)));
    Transaction tx = transfer(0x3A, script, false);
    LedgerValidator v = blockValidator(utxoFor(tx));
    v.setBlockEnforce(MonitoredRule.SCRIPT_WELL_FORMED, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(block(tx, witnessSet(), true), 0L));
    assertEquals(1, v.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED));
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
  }

  // ---- PlutusV4 witness scripts of a Dijkstra level -------------------------------------------

  @Test
  @DisplayName("(m+) a malformed PlutusV4 witness script (key 8) is MalformedScriptWitnesses")
  void aMalformedV4WitnessScriptIsRefused() {
    WitnessSet.PlutusScript bad =
        NdcWellFormedFixture.script(
            WitnessSet.PlutusScript.Language.V4, NdcWellFormedFixture.truncated(V3, 0).cbor());
    Transaction tx = transfer(0x3B, null, false);

    // Well-formedness alone is under test: the script is judged for it without being handed to the
    // TX-10 witness-hash rules, which would report this unneeded script as extraneous first
    // (Utxow.hs:277 precedes :301, see anUnneededMalformedWitnessScriptIsExtraneousFirst).
    LedgerValidator admission = blockValidator(utxoFor(tx));
    admission.setPlutusV4ScriptsForWellFormedness(List.of(bad));
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> admission.applyTransaction(tx, witnessSet()));
    ConwayApplyTxErr.MalformedScripts err =
        assertInstanceOf(
            ConwayApplyTxErr.MalformedScripts.class, rejected.structuredError().orElseThrow());
    assertArrayEquals(bad.scriptHash(), err.scriptHashes().get(0));

    // A hierarchy level hands them over for well-formedness only, and counts on a followed block.
    LedgerValidator level = blockValidator(utxoFor(tx));
    level.setScriptWellFormedMonitored(true);
    // This test's intent is the count-only route: SCRIPT_WELL_FORMED is enforced by default.
    level.setBlockEnforce(MonitoredRule.SCRIPT_WELL_FORMED, false);
    level.setPlutusV4ScriptsForWellFormedness(List.of(bad));
    assertDoesNotThrow(() -> level.requireInputsAndWitnesses(tx, witnessSet()));
    assertEquals(1, level.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
    assertTrue(
        level
            .monitoredDivergenceDetails(MonitoredRule.SCRIPT_WELL_FORMED)
            .get(0)
            .contains("MalformedScriptWitnesses"));
  }

  /**
   * UTXOW runs {@code babbageMissingScripts} (Dijkstra {@code Utxow.hs:277}, pin d93c6546) ahead of
   * {@code validateScriptsWellFormed} (:301), so a witness script that nothing needs AND does not
   * deserialise is reported as extraneous, as the first failure (admission validator).
   */
  @Test
  @DisplayName("(e+) an unneeded malformed witness script is ExtraneousScripts, not Malformed")
  void anUnneededMalformedWitnessScriptIsExtraneousFirst() {
    WitnessSet.PlutusScript bad = NdcWellFormedFixture.truncated(V3, 0);
    Transaction tx = transfer(0x3D, null, false);
    LedgerValidator admission = blockValidator(utxoFor(tx));
    ValidationException rejected =
        assertThrows(
            ValidationException.class, () -> admission.applyTransaction(tx, witnessSet(bad)));
    ConwayApplyTxErr.ExtraneousScripts err =
        assertInstanceOf(
            ConwayApplyTxErr.ExtraneousScripts.class, rejected.structuredError().orElseThrow());
    assertArrayEquals(bad.scriptHash(), err.scriptHashes().get(0));
  }

  @Test
  @DisplayName("(m-) a well-formed PlutusV4 witness script is judged and diverges nowhere")
  void aWellFormedV4WitnessScriptIsJudged() {
    WitnessSet.PlutusScript good =
        NdcWellFormedFixture.script(
            WitnessSet.PlutusScript.Language.V4, NdcWellFormedFixture.good(V3).cbor());
    Transaction tx = transfer(0x3C, null, false);
    LedgerValidator level = blockValidator(utxoFor(tx));
    level.setScriptWellFormedMonitored(true);
    level.setPlutusV4ScriptsForWellFormedness(List.of(good));
    assertDoesNotThrow(() -> level.requireInputsAndWitnesses(tx, witnessSet()));
    assertEquals(1, level.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED));
    assertEquals(0, level.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
  }

  // ---- operational failures are not ledger verdicts ------------------------------------------

  private static final PlutusRules RULES = PlutusRules.LEGACY_1_68;
  private static final int MAJOR = 10;

  @Test
  @DisplayName("(o+) a grammar/FLAT decode error is malformed")
  void aGrammarDecodeErrorIsMalformed() {
    WitnessSet.PlutusScript bad = NdcWellFormedFixture.truncated(V3, 0);
    assertFalse(ScriptWellFormedness.isWellFormed(bad, RULES, RULES.protocolVersion(MAJOR), MAJOR));
  }

  @Test
  @DisplayName("(o+) a phase-2 version failure is well-formed")
  void aPhase2VersionFailureIsWellFormed() {
    // A free variable: the program decodes whole and only the de Bruijn scope check fails, which
    // upstream reports in mkTermToEvaluate (phase 2), not in deserialiseScript.
    WitnessSet.PlutusScript freeVar =
        NdcWellFormedFixture.script(
            V3,
            NdcWellFormedFixture.wrapped(NdcWellFormedFixture.flatVariableProgram(TWO_32_PLUS_1)));
    assertTrue(
        ScriptWellFormedness.isWellFormed(freeVar, RULES, RULES.protocolVersion(MAJOR), MAJOR));
  }

  @Test
  @DisplayName("(o-) a non-decode failure is not swallowed into a ledger verdict")
  void aNonDecodeFailurePropagates() {
    // A caller bug (null plutus release): NullPointerException, outside the decode/grammar
    // taxonomy (CborException | IllegalArgumentException), must propagate rather than read as
    // malformed. The same narrowed catch lets an operational IllegalStateException (an
    // interrupted DeepStack decode), a RejectedExecutionException and a VirtualMachineError
    // through instead of manufacturing a deterministic MalformedScriptWitnesses refusal.
    WitnessSet.PlutusScript good = NdcWellFormedFixture.good(V3);
    assertThrows(
        NullPointerException.class, () -> ScriptWellFormedness.isWellFormed(good, null, 0, MAJOR));
  }
}
