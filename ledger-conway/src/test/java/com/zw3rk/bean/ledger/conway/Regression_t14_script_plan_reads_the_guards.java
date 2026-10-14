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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * T14 on the script-purpose plan: a needed native script's {@code script_require_guard} arm is
 * judged against the guards {@link LedgerValidator#setGuards} hands the validator, on the block
 * path ({@link LedgerValidator#followScriptPlan}) as on the witness rule.
 *
 * <p>Upstream has one native-script evaluator for every script purpose: {@code
 * validateDijkstraNativeScript} runs {@code evalDijkstraNativeScript} with the judged transaction's
 * {@code guardsTxBodyL} (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:343-352}; {@code RequireGuard cred -> cred
 * `OSet.member` guards}, {@code Dijkstra/Scripts.hs:598}). The relays' {@code
 * cardano-ledger-conway-1.22.1.0} and the Leios testnet's {@code d93c6546} are the same.
 *
 * <p>The plan evaluated every native script with no guards, so with the guards set a valid
 * transaction was counted as a plan failure, and refused when the plan is enforced.
 */
final class Regression_t14_script_plan_reads_the_guards {

  private static final byte[] GUARD_HASH = filled(28, 0x31);
  private static final byte[] OTHER_HASH = filled(28, 0x32);

  /** {@code [6, [0, GUARD_HASH]]}: satisfied when that key-hash credential is a guard. */
  private static final byte[] SCRIPT =
      new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(6)
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeBytes(GUARD_HASH)
          .toByteArray();

  private static final Transaction.Input LOCKED = new Transaction.Input(filled(32, 7), 0);

  @BeforeEach
  void countThePlan() {
    System.setProperty(ScriptPurposePlan.COUNT_PROPERTY, "true");
  }

  @AfterEach
  void clearCountProperty() {
    System.clearProperty(ScriptPurposePlan.COUNT_PROPERTY);
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (+) Count mode: the guard credential is a guard, so the plan holds and nothing is counted. */
  @Test
  void countModeCountsNoFailureWhenTheCredentialIsAGuard() {
    LedgerValidator validator = validator(Credential.keyHash(GUARD_HASH));
    assertDoesNotThrow(() -> validator.followScriptPlan(spend(), witnesses()));
    assertEquals(1, validator.scriptPlanJudgedCount(), "the plan was built");
    assertEquals(
        0,
        validator.scriptPlanDivergenceCount(),
        () -> validator.scriptPlanDivergenceDetails().toString());
  }

  /** (+) Enforced: the same transaction is not refused. */
  @Test
  void theEnforcedPlanAcceptsWhenTheCredentialIsAGuard() {
    LedgerValidator validator = validator(Credential.keyHash(GUARD_HASH));
    validator.setScriptPlanEnforce(true);
    assertDoesNotThrow(() -> validator.followScriptPlan(spend(), witnesses()));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (−) Count mode: the guards name another credential, so the arm fails and it is counted. */
  @Test
  void countModeCountsTheFailureWhenTheCredentialIsNoGuard() {
    LedgerValidator validator = validator(Credential.keyHash(OTHER_HASH));
    assertDoesNotThrow(() -> validator.followScriptPlan(spend(), witnesses()));
    assertEquals(1, validator.scriptPlanDivergenceCount());
    String detail = validator.scriptPlanDivergenceDetails().get(0);
    assertTrue(detail.contains("native script not satisfied"), detail);
  }

  /** (−) Enforced: no guards at all, as every Conway transaction, refuses the arm. */
  @Test
  void theEnforcedPlanRefusesWithoutGuards() {
    LedgerValidator validator = validator(null);
    validator.setScriptPlanEnforce(true);
    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.followScriptPlan(spend(), witnesses()));
    assertTrue(refused.getMessage().contains("native script not satisfied"), refused.getMessage());
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  /** A validator over {@link #LOCKED}, locked by {@link #SCRIPT}, with one guard (or none). */
  private static LedgerValidator validator(Credential guard) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        LOCKED,
        new UtxoEntry(
            10_000_000, Credential.scriptHash(NativeScript.hashOf(SCRIPT)), MultiAsset.EMPTY));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.setProtocolMajor(12);
    validator.setScriptPlanEnforce(false);
    if (guard != null) {
      validator.setGuards(Set.of(guard));
    }
    return validator;
  }

  private static WitnessSet witnesses() {
    return new WitnessSet(
        List.of(),
        List.of(
            new WitnessSet.NativeScriptWitness(
                NativeScript.hashOf(SCRIPT), NativeScript.decodeChecked(SCRIPT, 12), SCRIPT)));
  }

  private static Transaction spend() {
    return new Transaction(
        filled(32, 99),
        List.of(LOCKED),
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

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
