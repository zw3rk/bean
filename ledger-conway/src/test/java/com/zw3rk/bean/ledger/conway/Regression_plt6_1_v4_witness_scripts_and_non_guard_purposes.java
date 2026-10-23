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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * PLT6-1: the judged transaction's key-8 PlutusV4 witness scripts count as providers in the
 * script-purpose plan — including for non-guard purposes.
 *
 * <p>Before, {@link LedgerValidator#setPlutusV4WitnessScripts} kept only the script hashes (for the
 * TX-10 missing/extraneous tests) and the plan never saw the scripts, so every purpose a V4 script
 * served failed as {@code missing script}, even a guarding purpose that Dijkstra phase 2 would have
 * judged. Now the validator retains the scripts and hands them to {@link ScriptPurposePlan}, which
 * binds them as {@code WITNESS} providers and counts them in the extraneous-witness test.
 */
final class Regression_plt6_1_v4_witness_scripts_and_non_guard_purposes {

  private static final byte[] V4_BYTES = filled(10, 0x33);
  private static final WitnessSet.PlutusScript V4 =
      new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V4, V4_BYTES);
  private static final byte[] V4_HASH = V4.scriptHash();
  private static final Credential V4_GUARD = Credential.scriptHash(V4_HASH);

  @BeforeEach
  void pinNoLeiosGeneration() {
    // deferPlutusV4Runs is generation-gated: pin NONE so this file reads the same answer no
    // matter which test armed a generation before it in this JVM.
    LeiosPrototype.resetForTesting();
  }

  @AfterEach
  void unpinLeiosGeneration() {
    LeiosPrototype.resetForTesting();
  }

  /**
   * (+) no V4 scripts: the plan builds exactly as before. Passes before and after the fix (guards
   * against overcorrection).
   */
  @Test
  void noV4ScriptsBuildsExactlyAsBefore() {
    ScriptPurposePlan.Plan plan =
        assertDoesNotThrow(
            () ->
                ScriptPurposePlan.build(
                    emptyTx(), emptyWitnesses(), Map.of(), 12, Set.of(), Set.of(), List.of()));
    assertTrue(plan.purposes().isEmpty(), "no needs, no purposes: " + plan);
  }

  /**
   * (+) a non-guard V4 purpose served from a reference script still defers while no Leios
   * generation is armed. Passes before and after the fix (the X50 deferral is retained under NONE).
   */
  @Test
  void aReferenceV4SpendStillDefersWithNoLeiosGenerationArmed() {
    Transaction.Input spent = input(1);
    Transaction.Input ref = input(2);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        spent,
        new UtxoEntry(
            10_000_000,
            Credential.scriptHash(V4_HASH),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, inlineDatum()),
            0));
    utxo.put(ref, ConwayTx.decodeTxOutEntry(outputCarryingV4Reference()));

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> ScriptPurposePlan.build(spendingTx(spent, ref), spendRedeemer(), utxo, 12));
    assertTrue(refused.getMessage().contains("(deferred)"), refused.getMessage());
  }

  /**
   * (-) a guarding purpose served by a V4 witness script binds: the plan carries one GUARD purpose
   * with the V4 provider instead of failing as {@code missing script}. Before the fix this overload
   * does not exist (the V4 scripts never reach the plan), so this case fails there and passes here.
   */
  @Test
  void aV4GuardPurposeBindsItsV4WitnessScript() {
    ScriptPurposePlan.Plan plan =
        assertDoesNotThrow(
            () ->
                ScriptPurposePlan.build(
                    emptyTx(),
                    guardWitnesses(),
                    Map.of(),
                    12,
                    Set.of(),
                    Set.of(),
                    List.of(V4_GUARD),
                    List.of(V4)),
            "the V4 witness script provides the guarding need");
    assertEquals(1, plan.purposes().size(), "one guarding purpose: " + plan);
    ScriptPurposePlan.Purpose purpose = plan.purposes().get(0);
    assertEquals(WitnessSet.Redeemer.Tag.GUARD, purpose.tag());
    assertEquals(0, purpose.index());
    assertArrayEquals(V4_HASH, purpose.scriptHash());
    assertEquals(WitnessSet.PlutusScript.Language.V4, purpose.provider().plutus().language());
    assertEquals(ScriptPurposePlan.ProviderSource.WITNESS, purpose.provider().source());
  }

  /**
   * (-) the validator path: a validator that witnesses a V4 script for its guarding need takes the
   * plan. Before the fix the plan reported {@code missing script} for the GUARD pointer, so this
   * case fails there and passes here.
   */
  @Test
  void aValidatorJudgingAGuardedLevelTakesItsV4WitnessScript() {
    LedgerValidator validator = new LedgerValidator(new HashMap<>());
    validator.setScriptPlanEnforce(true);
    validator.setProtocolMajor(12);
    validator.setPlutusV4WitnessScripts(List.of(V4));
    validator.setOrderedGuards(List.of(V4_GUARD));

    ScriptPurposePlan.Plan plan =
        assertDoesNotThrow(
            () -> validator.followScriptPlan(emptyTx(), guardWitnesses()),
            "the V4 witness script provides the guarding need");
    assertEquals(1, plan.purposes().size(), "one guarding purpose: " + plan);
    assertEquals(WitnessSet.Redeemer.Tag.GUARD, plan.purposes().get(0).tag());
    assertArrayEquals(V4_HASH, plan.purposes().get(0).scriptHash());
  }

  /**
   * (-) a non-guard V4 purpose served from the witness set defers with its reason instead of
   * failing as {@code missing script}. Before the fix the plan never saw the V4 script, so the
   * message names a missing script; after the fix it names the deferral.
   */
  @Test
  void aWitnessV4SpendDefersInsteadOfReportingMissing() {
    Transaction.Input spent = input(7);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        spent,
        new UtxoEntry(
            10_000_000,
            Credential.scriptHash(V4_HASH),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, inlineDatum()),
            0));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.setScriptPlanEnforce(true);
    validator.setProtocolMajor(12);
    validator.setPlutusV4WitnessScripts(List.of(V4));
    validator.setHierarchyScripts(Map.of());

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () ->
                validator.requireInputsAndWitnesses(
                    spendingTx(spent, null), spendWitnessesWithV4()));
    assertTrue(refused.getMessage().contains("(deferred)"), refused.getMessage());
    assertTrue(
        refused.getMessage().contains(HexFormat.of().formatHex(V4_HASH)), refused.getMessage());
  }

  // ---- fixtures -------------------------------------------------------------------------------

  private static byte[] inlineDatum() {
    return new byte[] {(byte) 0xd8, 0x79, (byte) 0x80};
  }

  private static Transaction.Input input(int value) {
    return new Transaction.Input(filled(32, value), 0);
  }

  /** An empty transaction: no needs of its own, so only guarding needs can arise. */
  private static Transaction emptyTx() {
    return new Transaction(
        filled(32, 99),
        List.of(),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static Transaction spendingTx(Transaction.Input spent, Transaction.Input ref) {
    return new Transaction(
        filled(32, 99),
        List.of(spent),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        ref == null ? List.of() : List.of(ref),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        false,
        Governance.TxGovernance.EMPTY);
  }

  private static WitnessSet emptyWitnesses() {
    return new WitnessSet(
        List.of(), List.of(), false, List.of(), List.of(), List.of(), List.of(), List.of(),
        List.of());
  }

  private static WitnessSet.Redeemer redeemer(WitnessSet.Redeemer.Tag tag, int index) {
    return new WitnessSet.Redeemer(tag, index, null, inlineDatum(), 1, 1);
  }

  private static WitnessSet guardWitnesses() {
    return new WitnessSet(
        List.of(),
        List.of(),
        false,
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(redeemer(WitnessSet.Redeemer.Tag.GUARD, 0)));
  }

  private static WitnessSet spendRedeemer() {
    return new WitnessSet(
        List.of(),
        List.of(),
        false,
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(redeemer(WitnessSet.Redeemer.Tag.SPEND, 0)));
  }

  private static WitnessSet spendWitnessesWithV4() {
    return new WitnessSet(
        List.of(),
        List.of(),
        false,
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(redeemer(WitnessSet.Redeemer.Tag.SPEND, 0)));
  }

  /** A stored TxOut carrying the V4 script as a type-4 reference script. */
  private static byte[] outputCarryingV4Reference() {
    byte[] addr =
        ConwayCborDatasetWrappers.cat(ConwayCborDatasetWrappers.hex("61"), filled(28, 0x2a));
    // {@code [4, bytes]}: the {@code [type, script]} content of a Plutus reference script.
    byte[] content =
        ConwayCborDatasetWrappers.cat(
            new byte[] {(byte) 0x82, (byte) 4}, ConwayCborDatasetWrappers.bstr(V4_BYTES));
    return outputWith(addr, content);
  }

  private static byte[] outputWith(byte[] addr, byte[] content) {
    return ConwayCborDatasetWrappers.cat(
        ConwayCborDatasetWrappers.hex("a300"),
        ConwayCborDatasetWrappers.bstr(addr),
        ConwayCborDatasetWrappers.hex("01"),
        ConwayCborDatasetWrappers.hex("1a000f4240"),
        ConwayCborDatasetWrappers.hex("03"),
        ConwayCborDatasetWrappers.cborInCbor(content));
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
