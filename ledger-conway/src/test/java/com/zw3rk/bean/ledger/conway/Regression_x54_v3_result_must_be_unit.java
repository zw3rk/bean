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

import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.input;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.plutusTx;
import static com.zw3rk.bean.ledger.conway.Phase2AdmitFixture.scriptLocked;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * X54: a PlutusV3 script that evaluates without error must end in the unit constant; any other
 * result is a script failure. PlutusV1 and PlutusV2 are exempt.
 *
 * <p>The rule is plutus-ledger-api's {@code processLogsAndErrors}, run by both {@code
 * evaluateScriptRestricting} and {@code evaluateScriptCounting} on every successful evaluation:
 *
 * <pre>{@code
 * UPLC.CekSuccessConstant (Some (ValueOf DefaultUniUnit ())) -> pure ()
 * UPLC.CekSuccessConstant {} -> handleOldVersions
 * UPLC.CekSuccessNonConstant {} -> handleOldVersions
 * where
 *   handleOldVersions = unless (ll == PlutusV1 || ll == PlutusV2) $ throwError InvalidReturnValue
 * }</pre>
 *
 * at plutus 1.68.0.0 ({@code 0768946c}) {@code PlutusLedgerApi/Common/Eval.hs:298-308}, identical
 * at 1.56.0.0 ({@code :297-307}), at bean's cited {@code 252301cb} ({@code :298-308}) and at
 * 1.71.0.0 ({@code 261766ad}, {@code :313-323}). The ledger reaches it through {@code
 * PV3.evaluateScriptRestricting} for a V3 script — cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:568-571}, and the relays'
 * cardano-ledger-conway-1.22.1.0 tree {@code :523-526} — and turns the {@code Left} into a failed
 * script ({@code Cardano/Ledger/Plutus/Evaluate.hs:376-380} at the pin, {@code :388-392} at the
 * relays' tree).
 *
 * <p>So the verdict changes in every place bean runs phase 2: the mempool refuses the transaction,
 * the block path refuses {@code is_valid=true} and accepts {@code is_valid=false} for it, and the
 * forge's re-check never carries it.
 */
final class Regression_x54_v3_result_must_be_unit {

  /** Succeeds with the unit constant: the one result every language accepts. */
  private static final String V3_UNIT = "(program 1.0.0 (lam ctx (con unit ())))";

  /** Succeeds with {@code True}: a V1/V2-style validator result, not a valid V3 one. */
  private static final String V3_TRUE = "(program 1.0.0 (lam ctx (con bool True)))";

  private static final long BUDGET = 10_000_000L;

  // ---- Phase2Validator: the result check itself ------------------------------------------------

  /**
   * (−) Each non-unit V3 result fails as {@code InvalidReturnValue}: other constants ({@code
   * CekSuccessConstant}) and non-constants such as a lambda, a delay, a constructor or a partial
   * builtin ({@code CekSuccessNonConstant}). A delayed unit is not the unit constant.
   */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "(program 1.0.0 (lam ctx (con bool True)))",
        "(program 1.0.0 (lam ctx (con bool False)))",
        "(program 1.0.0 (lam ctx (con integer 0)))",
        "(program 1.0.0 (lam ctx (con data (I 0))))",
        "(program 1.0.0 (lam ctx (con bytestring #00)))",
        "(program 1.0.0 (lam ctx ctx))",
        "(program 1.0.0 (lam ctx (lam x x)))",
        "(program 1.0.0 (lam ctx (delay (con unit ()))))",
        "(program 1.1.0 (lam ctx (constr 0)))",
        "(program 1.0.0 (lam ctx [(builtin addInteger) (con integer 1)]))"
      })
  @DisplayName("(-) a V3 script that ends in anything but unit fails with InvalidReturnValue")
  void v3NonUnitResultFails(String program) {
    WitnessSet.PlutusScript script = script(WitnessSet.PlutusScript.Language.V3, program);
    Phase2Validator.Result r = evaluateMint(script);
    assertFalse(r.valid(), "a V3 script whose result is not unit is a phase-2 failure");
    assertTrue(r.failedRedeemers().get(0), "the redeemer of that script is the failed one");
    assertTrue(
        r.errors().stream().anyMatch(e -> e.contains("InvalidReturnValue")),
        () -> "the failure is named as upstream names it, got " + r.errors());
    assertFalse(
        logicallyValid(script),
        "the counting-mode verdict applies the same check (evaluateScriptCounting does)");
  }

  /** (+) The same V3 shape that ends in unit succeeds. */
  @Test
  @DisplayName("(+) a V3 script that ends in unit succeeds")
  void v3UnitResultSucceeds() {
    WitnessSet.PlutusScript script = script(WitnessSet.PlutusScript.Language.V3, V3_UNIT);
    Phase2Validator.Result r = evaluateMint(script);
    assertTrue(r.valid(), () -> "a unit-returning V3 script passes, got " + r.errors());
    assertTrue(logicallyValid(script));
  }

  /** (+) V1 and V2 are exempt: a non-unit result, constant or not, still succeeds. */
  @ParameterizedTest
  @ValueSource(
      strings = {
        "(program 1.0.0 (lam r (lam ctx (con bool True))))",
        "(program 1.0.0 (lam r (lam ctx (con integer 42))))",
        "(program 1.0.0 (lam r (lam ctx (lam x x))))"
      })
  @DisplayName("(+) V1 and V2 scripts that end in a non-unit value still succeed")
  void v1AndV2NonUnitResultsStillSucceed(String program) {
    for (WitnessSet.PlutusScript.Language language :
        List.of(WitnessSet.PlutusScript.Language.V1, WitnessSet.PlutusScript.Language.V2)) {
      WitnessSet.PlutusScript script = script(language, program);
      Phase2Validator.Result r = evaluateMint(script);
      assertTrue(r.valid(), () -> language + " is exempt from the unit check, got " + r.errors());
      assertTrue(logicallyValid(script), language + " counting-mode verdict");
    }
  }

  // ---- the mempool ---------------------------------------------------------------------------

  /** (−) Admission refuses a spend whose V3 validator returns {@code True}. */
  @Test
  @DisplayName("(-) the mempool refuses a V3 spend whose script returns True")
  void mempoolRefusesAV3SpendReturningTrue() {
    WitnessSet.PlutusScript script = Phase2AdmitFixture.v3(V3_TRUE);
    Transaction.Input in = input(0x54, 0);
    Transaction.Input collateral = input(0xC5, 4);
    Mempool mempool = Phase2AdmitFixture.mempool(spendUtxo(script, in, collateral));

    byte[] tx = plutusTx(in, collateral, 3_000_000L, script, BUDGET, BUDGET);
    Mempool.Rejected rejected = assertInstanceOf(Mempool.Rejected.class, mempool.admit(tx));
    assertTrue(rejected.reason().contains("InvalidReturnValue"), rejected.reason());
    assertInstanceOf(
        ConwayApplyTxErr.ValidationTagMismatch.class, rejected.structured().orElseThrow());
    assertFalse(mempool.hasTx(Phase2AdmitFixture.txId(tx)), "a refused transaction is not held");
  }

  /** (+) The same spend with a unit-returning V3 validator is admitted. */
  @Test
  @DisplayName("(+) the mempool admits the same V3 spend whose script returns unit")
  void mempoolAdmitsTheSameSpendReturningUnit() {
    WitnessSet.PlutusScript script = Phase2AdmitFixture.v3(V3_UNIT);
    Transaction.Input in = input(0x55, 0);
    Transaction.Input collateral = input(0xC5, 5);
    Mempool mempool = Phase2AdmitFixture.mempool(spendUtxo(script, in, collateral));

    byte[] tx = plutusTx(in, collateral, 3_000_000L, script, BUDGET, BUDGET);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(tx));
    assertTrue(mempool.hasTx(Phase2AdmitFixture.txId(tx)));
  }

  // ---- the forge re-check --------------------------------------------------------------------

  /**
   * (−)/(+) The forge's re-judge ({@link Mempool#forgeSnapshotUnder}) re-applies every held
   * transaction through the same phase-2 evaluation as admission: the unit spend is forgeable, the
   * {@code True} spend never is. (Admission already refuses it, so no public path holds it for the
   * re-judge to drop on its own; before the fix it was held and forged.)
   */
  @Test
  @DisplayName("(-) the forge re-check never carries a V3 spend whose script returns True")
  void forgeRecheckCarriesOnlyTheUnitSpend() {
    WitnessSet.PlutusScript unit = Phase2AdmitFixture.v3(V3_UNIT);
    WitnessSet.PlutusScript yes = Phase2AdmitFixture.v3(V3_TRUE);
    Transaction.Input a = input(0x56, 0);
    Transaction.Input b = input(0x57, 0);
    Transaction.Input collateralA = input(0xC5, 6);
    Transaction.Input collateralB = input(0xC5, 7);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(a, scriptLocked(unit, 3_000_000L));
    utxo.put(b, scriptLocked(yes, 3_000_000L));
    utxo.put(collateralA, UtxoEntry.ofCoin(5_000_000L));
    utxo.put(collateralB, UtxoEntry.ofCoin(5_000_000L));
    Mempool mempool = Phase2AdmitFixture.mempool(utxo);

    byte[] good = plutusTx(a, collateralA, 3_000_000L, unit, BUDGET, BUDGET);
    byte[] bad = plutusTx(b, collateralB, 3_000_000L, yes, BUDGET, BUDGET);
    mempool.admit(good);
    mempool.admit(bad);

    List<Mempool.Tx> forgeable =
        mempool.forgeSnapshotUnder(500L, Phase2AdmitFixture.FREE, mempool.protocolMajor());
    assertTrue(forgeable != null, "a full-validation mempool publishes a forge view");
    assertTrue(contains(forgeable, good), "the unit-returning spend is forgeable");
    assertFalse(
        contains(forgeable, bad), "a V3 spend whose script returns True must never be signed");
  }

  // ---- the block path ------------------------------------------------------------------------

  /**
   * (−) A block declaring {@code is_valid=true} for a V3 spend returning {@code True} is refused.
   */
  @Test
  @DisplayName("(-) the block path refuses is_valid=true for a V3 script that returns True")
  void blockPathRefusesIsValidTrueForANonUnitResult() {
    withEnforcement(
        () -> {
          WitnessSet.PlutusScript yes = Phase2AdmitFixture.v3(V3_TRUE);
          ValidationException refused =
              assertThrows(ValidationException.class, () -> applyBlockSpend(yes, 0x60, true));
          assertTrue(refused.getMessage().contains("declared is_valid=true"), refused.getMessage());
        });
  }

  /**
   * (+) A block declaring {@code is_valid=false} for the same spend is accepted: collateral is
   * consumed and the regular input stays unspent.
   */
  @Test
  @DisplayName("(+) the block path accepts is_valid=false for a V3 script that returns True")
  void blockPathAcceptsIsValidFalseForANonUnitResult() {
    withEnforcement(
        () -> {
          WitnessSet.PlutusScript yes = Phase2AdmitFixture.v3(V3_TRUE);
          LedgerValidator v =
              assertDoesNotThrow(
                  () -> applyBlockSpend(yes, 0x70, false),
                  "the chain's is_valid=false matches the local verdict");
          assertFalse(v.contains(blockInput(0x71)), "the collateral is consumed");
          assertTrue(v.contains(blockInput(0x70)), "the regular input stays unspent");
        });
  }

  /** (+) The unit-returning neighbour: {@code is_valid=true} applies as valid. */
  @Test
  @DisplayName("(+) the block path applies is_valid=true for a V3 script that returns unit")
  void blockPathAppliesIsValidTrueForAUnitResult() {
    withEnforcement(
        () -> {
          WitnessSet.PlutusScript unit = Phase2AdmitFixture.v3(V3_UNIT);
          LedgerValidator v = assertDoesNotThrow(() -> applyBlockSpend(unit, 0x80, true));
          assertFalse(v.contains(blockInput(0x80)), "the regular input is spent");
          assertTrue(v.contains(blockInput(0x81)), "the collateral is untouched");
          assertTrue(
              v.contains(new Transaction.Input(filled(32, 0x82), 0)), "the output is produced");
        });
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static WitnessSet.PlutusScript script(
      WitnessSet.PlutusScript.Language language, String program) {
    byte[] flat = UplcFlatEncoder.encode(UplcParser.toDeBruijn(UplcParser.parse(program)));
    return new WitnessSet.PlutusScript(language, new CborWriter().writeBytes(flat).toByteArray());
  }

  /** The script as the only witness of a one-policy mint, with one MINT redeemer. */
  private static WitnessSet mintWitnesses(WitnessSet.PlutusScript script) {
    List<WitnessSet.PlutusScript> mine = List.of(script);
    List<WitnessSet.PlutusScript> none = List.of();
    WitnessSet.Redeemer redeemer =
        new WitnessSet.Redeemer(
            WitnessSet.Redeemer.Tag.MINT, 0, null, new byte[] {0x00}, BUDGET, BUDGET);
    return new WitnessSet(
        List.of(),
        List.of(),
        script.language() == WitnessSet.PlutusScript.Language.V1 ? mine : none,
        script.language() == WitnessSet.PlutusScript.Language.V2 ? mine : none,
        script.language() == WitnessSet.PlutusScript.Language.V3 ? mine : none,
        List.of(),
        List.of(redeemer));
  }

  private static Transaction mintTx(WitnessSet.PlutusScript script) {
    MultiAsset mint =
        new MultiAsset(Map.of(new AssetId(script.scriptHash(), new byte[] {'x'}), BigInteger.ONE));
    return new Transaction(
        filled(32, 0x54),
        List.of(),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
        mint,
        List.of(),
        0,
        -1,
        List.of(),
        List.of());
  }

  private static Phase2Validator.Result evaluateMint(WitnessSet.PlutusScript script) {
    return Phase2Validator.evaluateScripts(mintTx(script), mintWitnesses(script), null, Map.of());
  }

  private static boolean logicallyValid(WitnessSet.PlutusScript script) {
    return Phase2Validator.logicallyValidCounting(
        mintTx(script),
        mintWitnesses(script),
        null,
        Map.of(),
        null,
        Phase2Validator.DEFAULT_PROTOCOL_MAJOR);
  }

  private static Map<Transaction.Input, UtxoEntry> spendUtxo(
      WitnessSet.PlutusScript script, Transaction.Input in, Transaction.Input collateral) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(in, scriptLocked(script, 3_000_000L));
    utxo.put(collateral, UtxoEntry.ofCoin(5_000_000L));
    return utxo;
  }

  private static boolean contains(List<Mempool.Tx> txs, byte[] standalone) {
    byte[] id = Phase2AdmitFixture.txId(standalone);
    return txs.stream().anyMatch(held -> Arrays.equals(held.transaction().txId(), id));
  }

  private static Transaction.Input blockInput(int seed) {
    return new Transaction.Input(filled(32, seed), 0);
  }

  /**
   * Apply, under the enforced script-purpose plan, a block transaction spending a {@code
   * script}-locked input ({@code seed}) into one output, pledging collateral ({@code seed + 1}),
   * with txid {@code seed + 2} and the given {@code is_valid}.
   */
  private static LedgerValidator applyBlockSpend(
      WitnessSet.PlutusScript script, int seed, boolean declared) {
    Transaction.Input regular = blockInput(seed);
    Transaction.Input collateral = blockInput(seed + 1);
    Transaction tx =
        new Transaction(
            filled(32, seed + 2),
            List.of(regular),
            List.of(new Transaction.Output(filled(29, 0), Transaction.Value.ada(10))),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(collateral), null, 0));
    WitnessSet witnesses =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(script),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND,
                    0,
                    null,
                    new byte[] {(byte) 0xd8, 0x79, (byte) 0x80},
                    BUDGET,
                    BUDGET)));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        regular,
        new UtxoEntry(
            10,
            Credential.scriptHash(script.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0x80}),
            0));
    utxo.put(collateral, UtxoEntry.ofCoin(10));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(
            tx, new byte[10], witnesses, new byte[] {(byte) 0xa0}, null, declared));
    return validator;
  }

  private static void withEnforcement(Runnable body) {
    String prior = System.getProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY);
    try {
      System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, "true");
      body.run();
    } finally {
      if (prior == null) {
        System.clearProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY);
      } else {
        System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, prior);
      }
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
