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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/** Completed work must agree with the sequential ledger's exact read set and environment. */
final class PrevalidatedPhase2ReuseTest {
  private static final long SLOT = 10;
  private static final Transaction.Input SPEND = new Transaction.Input(bytes(1), 0);
  private static final Transaction.Input REFERENCE = new Transaction.Input(bytes(2), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(bytes(3), 0);

  private record Fixture(
      ConwayBlockBody.BlockTransaction block, Map<Transaction.Input, UtxoEntry> inputs) {
    LedgerValidator validator() {
      LedgerValidator v = new LedgerValidator(new HashMap<>(inputs));
      v.setScriptPlanEnforce(true);
      v.setBlockEnforce(MonitoredRule.PLUTUS_TEXT_MEMORY, false);
      return v;
    }

    LedgerValidator.PrevalidatedPhase2 token() {
      return validator().prevalidatePhase2(block.tx(), block.witnessSet(), OptionalLong.of(SLOT));
    }
  }

  @Test
  void matchingStateReusesForBothValidityBranches() {
    for (boolean valid : List.of(true, false)) {
      Fixture f = fixture(valid);
      var token = f.token();
      assertNotNull(token);
      assertEquals(valid, token.result().valid());
      LedgerValidator sequential = f.validator();
      sequential.applyBlockTransaction(f.block(), SLOT, token);
      assertEquals(1, sequential.phase2ReuseCount());
      assertEquals(0, sequential.phase2EvaluationCount());
      assertEquals(!valid, sequential.contains(SPEND));
      assertEquals(valid, sequential.contains(COLLATERAL));
      assertTrue(sequential.contains(REFERENCE));
    }
  }

  @Test
  void changedSpendDatumAndReferenceContentsFallBack() {
    for (Transaction.Input changed : List.of(SPEND, REFERENCE)) {
      Fixture f = fixture(true);
      var token = f.token();
      UtxoEntry old = f.inputs().get(changed);
      f.inputs()
          .put(
              changed,
              new UtxoEntry(
                  old.coin(),
                  old.paymentCredential(),
                  null,
                  old.assets(),
                  null,
                  new Transaction.Output.OutputDatum(null, new byte[] {1})));
      assertEquivalentToFresh(f, token, v -> {}, SLOT);
    }
  }

  @Test
  void changedSpendCanTurnParallelSuccessIntoSequentialCollectionFailure() {
    Fixture f = fixture(true);
    var token = f.token();
    UtxoEntry old = f.inputs().get(SPEND);
    f.inputs().put(SPEND, UtxoEntry.ofCoin(old.coin()));
    assertEquivalentToFresh(f, token, v -> {}, SLOT);
    assertThrows(
        ValidationException.class,
        () -> f.validator().applyBlockTransaction(f.block(), SLOT, token));
  }

  @Test
  void tokenDoesNotExposeMutableResultBits() {
    Fixture f = fixture(false);
    var token = f.token();
    var before = token.result().failedRedeemers();
    token.result().failedRedeemers().clear();
    assertEquals(before, token.result().failedRedeemers());
  }

  @Test
  void differentTransactionAndWitnessObjectsFallBack() {
    Fixture evaluated = fixture(true);
    Fixture sequential = fixture(true);
    assertEquivalentToFresh(sequential, evaluated.token(), v -> {}, SLOT);
  }

  @Test
  void changedEnvironmentFallsBack() {
    List<Consumer<LedgerValidator>> changes =
        List.of(
            v -> v.setProtocolMajor(9),
            v -> v.setBlockEnforce(MonitoredRule.PLUTUS_TEXT_MEMORY, true),
            v -> v.setScriptPlanEnforce(false),
            v ->
                v.setForecastHorizon(
                    new ForecastHorizon(100, OptionalLong.empty(), ForecastHorizon.Kind.EXPLICIT)),
            v -> v.setGuards(java.util.Set.of(Credential.scriptHash(new byte[28]))));
    for (Consumer<LedgerValidator> change : changes) {
      Fixture f = fixture(true);
      assertEquivalentToFresh(f, f.token(), change, SLOT);
    }
    Fixture f = fixture(true);
    assertEquivalentToFresh(f, f.token(), v -> {}, SLOT + 1);
  }

  @Test
  void changedParametersAndClockCannotReuse() {
    Fixture f = fixture(true);
    var token = f.token();
    for (boolean parameters : List.of(true, false)) {
      ProtocolParams params = parameters ? new ProtocolParams(0, 0, 0, 0) : null;
      SlotTime clock = parameters ? null : SlotTime.of(1000, 0);
      LedgerValidator actual =
          new LedgerValidator(new HashMap<>(f.inputs()), params, -1, null, clock);
      LedgerValidator fresh =
          new LedgerValidator(new HashMap<>(f.inputs()), params, -1, null, clock);
      actual.setScriptPlanEnforce(true);
      fresh.setScriptPlanEnforce(true);
      assertFalse(
          actual.matches(token, f.block().tx(), f.block().witnessSet(), OptionalLong.of(SLOT)));
      assertEquals(verdict(fresh, f.block(), SLOT, null), verdict(actual, f.block(), SLOT, token));
      assertEquals(0, actual.phase2ReuseCount());
    }
  }

  @Test
  void missingInputHasNoTokenAndCannotBecomeSuccess() {
    Fixture f = fixture(true);
    var completed = f.token();
    f.inputs().remove(SPEND);
    assertNull(f.token());
    assertEquivalentToFresh(f, completed, v -> {}, SLOT);
    LedgerValidator actual = f.validator();
    assertThrows(
        ValidationException.class, () -> actual.applyBlockTransaction(f.block(), SLOT, null));
    assertEquals(0, actual.phase2ReuseCount());
  }

  @Test
  void validityTagAndPhaseOneStillBind() {
    Fixture f = fixture(true);
    var token = f.token();
    var falseTag =
        new ConwayBlockBody.BlockTransaction(
            f.block().tx(),
            f.block().bodyBytes(),
            f.block().witnessSet(),
            f.block().witnessBytes(),
            null,
            false);
    assertThrows(
        ValidationException.class,
        () -> f.validator().applyBlockTransaction(falseTag, SLOT, token));
    f.inputs().remove(COLLATERAL);
    assertEquivalentToFresh(f, token, v -> {}, SLOT);
  }

  private static void assertEquivalentToFresh(
      Fixture f,
      LedgerValidator.PrevalidatedPhase2 token,
      Consumer<LedgerValidator> change,
      long slot) {
    LedgerValidator actual = f.validator();
    LedgerValidator fresh = f.validator();
    change.accept(actual);
    change.accept(fresh);
    assertEquals(verdict(fresh, f.block(), slot, null), verdict(actual, f.block(), slot, token));
    assertEquals(0, actual.phase2ReuseCount());
    assertEquals(fresh.phase2EvaluationCount(), actual.phase2EvaluationCount());
    for (Transaction.Input input : f.inputs().keySet()) {
      assertEquals(fresh.contains(input), actual.contains(input));
    }
  }

  private static String verdict(
      LedgerValidator v,
      ConwayBlockBody.BlockTransaction b,
      long slot,
      LedgerValidator.PrevalidatedPhase2 token) {
    try {
      v.applyBlockTransaction(b, slot, token);
      return "accepted";
    } catch (ValidationException e) {
      return e.getMessage();
    }
  }

  private static Fixture fixture(boolean valid) {
    var script =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V3,
            new CborWriter()
                .writeBytes(
                    UplcFlatEncoder.encode(
                        UplcParser.toDeBruijn(
                            UplcParser.parse(
                                valid
                                    ? "(program 1.0.0 (lam ctx (con unit ())))"
                                    : "(program 1.0.0 (lam ctx (error)))"))))
                .toByteArray());
    Transaction tx =
        new Transaction(
            bytes(4),
            List.of(SPEND),
            List.of(),
            10,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(COLLATERAL), null, 0),
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(REFERENCE),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            false);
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
                    10_000_000,
                    10_000_000)));
    Map<Transaction.Input, UtxoEntry> inputs = new HashMap<>();
    inputs.put(
        SPEND,
        new UtxoEntry(
            10,
            Credential.scriptHash(script.scriptHash()),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            new Transaction.Output.OutputDatum(null, new byte[] {(byte) 0x80}),
            0));
    inputs.put(
        REFERENCE,
        new UtxoEntry(1, Credential.keyHash(new byte[28]), MultiAsset.EMPTY));
    inputs.put(COLLATERAL, UtxoEntry.ofCoin(10));
    return new Fixture(
        new ConwayBlockBody.BlockTransaction(
            tx, new byte[10], witnesses, new byte[] {(byte) 0xa0}, null, valid),
        inputs);
  }

  private static byte[] bytes(int value) {
    byte[] bytes = new byte[32];
    bytes[0] = (byte) value;
    return bytes;
  }
}
