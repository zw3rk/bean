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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NDC-1: the block path counts, per {@link MonitoredRule#PLUTUS_TEXT_MEMORY}, a chain-valid
 * transaction whose scripts the character-count {@code Text} measure (variant C, protocol major 10)
 * would have failed but the legacy bytes measure passed: the harmful direction, which must be zero
 * before the rule is enforced. For an {@code is_valid = false} transaction it is the benign repair:
 * the character measure agrees with the chain, so nothing is counted. The count never changes the
 * transition. Enforcing the rule moves the verdict to the character measure.
 *
 * <p>plutus {@code 48e9bf08f4} {@code Default/Builtins.hs:1502-1582}, {@code
 * ExMemoryUsage.hs:325-340}.
 */
final class Regression_ndc1_ledger_counts_text_measure_divergence {

  private static final long BIG = 10_000_000L;
  private static final String PROGRAM =
      "(program 1.0.0 (lam ctx [(lam x (con unit ())) [[(builtin appendString) (con string \""
          + "a".repeat(40)
          + "\")] (con string \""
          + "a".repeat(40)
          + "\")]]))";

  private static ProtocolParams deployed() {
    CostModels cm =
        new CostModels(
            Map.of(
                CostModels.PLUTUS_V1,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V1, CostModelTemplate.VARIANT_D),
                CostModels.PLUTUS_V2,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V2, CostModelTemplate.VARIANT_D),
                CostModels.PLUTUS_V3,
                CostModelFromFlat.flatten(PlutusLanguage.PLUTUS_V3, CostModelTemplate.VARIANT_C)));
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, cm);
  }

  /** The memory the legacy measure spends, measured through the same phase-2 entry point. */
  private static long legacyMem(WitnessSet.PlutusScript script) {
    WitnessSet.Redeemer big = redeemer(BIG);
    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(
            spendTx(script, 1),
            witnesses(script, big),
            deployed(),
            utxo(script, 1),
            null,
            10,
            null,
            com.zw3rk.bean.plutus.uplc.CostModel.TextMeasureMode.COUNT);
    assertTrue(r.valid(), r.errors().toString());
    return r.budgetUsed().memory();
  }

  private static LedgerValidator apply(
      WitnessSet.PlutusScript script, long declaredMem, boolean isValid, boolean enforceRule) {
    LedgerValidator validator = new LedgerValidator(utxo(script, 1), deployed());
    validator.setProtocolMajor(10);
    validator.setBlockEnforce(MonitoredRule.PLUTUS_TEXT_MEMORY, enforceRule);
    WitnessSet ws = witnesses(script, redeemer(declaredMem));
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(
            spendTx(script, 1), new byte[10], ws, new byte[] {(byte) 0xa0}, null, isValid));
    return validator;
  }

  /** (+) chain-valid, legacy passes, character measure would fail: counted once, tx applies. */
  @Test
  void aChainValidTransactionTheCharacterMeasureWouldFailIsCounted() {
    WitnessSet.PlutusScript script = script();
    long between = legacyMem(script) + 30;
    LedgerValidator v = apply(script, between, true, false);
    assertEquals(1, v.monitoredDivergenceCount(MonitoredRule.PLUTUS_TEXT_MEMORY));
    assertEquals(1, v.monitoredJudged(MonitoredRule.PLUTUS_TEXT_MEMORY));
    assertEquals(0, v.phase2DivergenceCount(), "the transition is the chain's, no phase-2 clash");
    assertTrue(v.contains(new Transaction.Input(txId(1), 0)), "and the transaction applied");
  }

  /** (-) a budget that holds both measures: judged, not diverged. */
  @Test
  void aBudgetThatHoldsBothIsNotCounted() {
    WitnessSet.PlutusScript script = script();
    LedgerValidator v = apply(script, legacyMem(script) + 60, true, false);
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.PLUTUS_TEXT_MEMORY));
    assertEquals(1, v.monitoredJudged(MonitoredRule.PLUTUS_TEXT_MEMORY));
  }

  /** (-) from protocol major 11 nothing is judged. */
  @Test
  void atProtocol11NothingIsJudged() {
    WitnessSet.PlutusScript script = script();
    LedgerValidator validator = new LedgerValidator(utxo(script, 1), deployed());
    validator.setProtocolMajor(11);
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(
            spendTx(script, 1),
            new byte[10],
            witnesses(script, redeemer(legacyMem(script) + 30)),
            new byte[] {(byte) 0xa0},
            null,
            true));
    assertEquals(0, validator.monitoredDivergenceCount(MonitoredRule.PLUTUS_TEXT_MEMORY));
    assertEquals(0, validator.monitoredJudged(MonitoredRule.PLUTUS_TEXT_MEMORY));
  }

  /**
   * (-) The benign direction: is_valid=false and the character measure fails it, as the chain says.
   * Enforced, the local verdict matches the flag and no phase-2 disagreement is raised; counting,
   * the legacy measure disagrees with the flag (the pre-existing phase-2 monitor) and the rule
   * counts nothing.
   */
  @Test
  void anIsValidFalseTransactionIsARepairNotADivergence() {
    WitnessSet.PlutusScript script = script();
    long between = legacyMem(script) + 30;
    LedgerValidator counting = applyInvalid(script, between, false);
    assertEquals(0, counting.monitoredDivergenceCount(MonitoredRule.PLUTUS_TEXT_MEMORY));
    assertEquals(
        1, counting.phase2DivergenceCount(), "the legacy measure passes what the chain failed");
    LedgerValidator enforcing = applyInvalid(script, between, true);
    assertEquals(0, enforcing.monitoredDivergenceCount(MonitoredRule.PLUTUS_TEXT_MEMORY));
    assertEquals(
        0, enforcing.phase2DivergenceCount(), "the character measure agrees with the flag");
  }

  /** (+) Enforced, a chain-valid transaction the character measure fails is a phase-2 clash. */
  @Test
  void enforcedTheCharacterMeasureDecidesTheVerdict() {
    WitnessSet.PlutusScript script = script();
    LedgerValidator v = apply(script, legacyMem(script) + 30, true, true);
    assertEquals(0, v.monitoredDivergenceCount(MonitoredRule.PLUTUS_TEXT_MEMORY), "not counted");
    assertEquals(1, v.phase2DivergenceCount(), "the verdict itself now disagrees with the chain");
  }

  private static LedgerValidator applyInvalid(
      WitnessSet.PlutusScript script, long declaredMem, boolean enforceRule) {
    Transaction.Input collateral = new Transaction.Input(filled(32, 2), 0);
    Map<Transaction.Input, UtxoEntry> utxo = utxo(script, 1);
    utxo.put(collateral, UtxoEntry.ofCoin(10));
    Transaction tx =
        new Transaction(
            txId(1),
            List.of(input(1)),
            List.of(),
            10, // the fee the collateral pays
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(collateral), null, 0));
    LedgerValidator validator = new LedgerValidator(utxo, deployed());
    validator.setProtocolMajor(10);
    validator.setBlockEnforce(MonitoredRule.PLUTUS_TEXT_MEMORY, enforceRule);
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(
            tx,
            new byte[10],
            witnesses(script, redeemer(declaredMem)),
            new byte[] {(byte) 0xa0},
            null,
            false));
    return validator;
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static WitnessSet.PlutusScript script() {
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(PROGRAM)));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3, new CborWriter().writeBytes(flat).toByteArray());
  }

  private static WitnessSet.Redeemer redeemer(long mem) {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.SPEND,
        0,
        null,
        new byte[] {(byte) 0xd8, 0x79, (byte) 0x80},
        mem,
        BIG);
  }

  private static WitnessSet witnesses(WitnessSet.PlutusScript script, WitnessSet.Redeemer r) {
    return new WitnessSet(
        List.of(), List.of(), List.of(), List.of(), List.of(script), List.of(), List.of(r));
  }

  private static Transaction.Input input(int seed) {
    return new Transaction.Input(filled(32, seed), 0);
  }

  private static byte[] txId(int seed) {
    return filled(32, seed + 2);
  }

  private static Transaction spendTx(WitnessSet.PlutusScript script, int seed) {
    return new Transaction(
        txId(seed),
        List.of(input(seed)),
        List.of(new Transaction.Output(filled(29, 0), Transaction.Value.ada(10))),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(
            List.of(new Transaction.Input(filled(32, seed + 1), 0)), null, 0));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo(WitnessSet.PlutusScript script, int seed) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        input(seed),
        new UtxoEntry(
            10,
            Credential.scriptHash(script.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0x80}),
            0));
    utxo.put(new Transaction.Input(filled(32, seed + 1), 0), UtxoEntry.ofCoin(10));
    return utxo;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
