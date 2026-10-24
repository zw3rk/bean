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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript.Language;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * NDC-A14: in admission mode {@link LedgerValidator#requireScriptsWellFormed} judges the scripts of
 * the last {@link Transaction} + {@link WitnessSet} reference pair once — {@code Mempool.validate}
 * judges and {@code applyTransaction} re-judges the same references on the same instance. The cache
 * key is the reference pair: the same transaction with a different witness, or a different
 * transaction with the same witness, is judged again.
 */
final class Regression_ndc_a14_wellformed_cache {

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static Transaction tx(Transaction.Output... outputs) {
    return new Transaction(
        filled(32, 1),
        List.of(new Transaction.Input(filled(32, 2), 0)),
        List.of(outputs),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE);
  }

  private static Transaction.Output output(WitnessSet.PlutusScript reference) {
    return new Transaction.Output(filled(29, 0x61), Transaction.Value.ada(2_000_000), 0, reference);
  }

  private static WitnessSet witnesses(WitnessSet.PlutusScript... scripts) {
    List<WitnessSet.PlutusScript> v1 = Arrays.asList(scripts);
    return new WitnessSet(List.of(), List.of(), v1, List.of(), List.of(), List.of(), List.of());
  }

  private static LedgerValidator validator() {
    return new LedgerValidator(Map.of(), new ProtocolParams(0, 0));
  }

  /** Flat garbage is not a script at any generation: judging it always fails. */
  private static WitnessSet.PlutusScript garbageScript() {
    return new WitnessSet.PlutusScript(Language.V1, new byte[] {0x00});
  }

  @Test
  void sameReferencesTwicePasses() {
    LedgerValidator v = validator();
    Transaction tx = tx();
    WitnessSet ws = witnesses();
    assertDoesNotThrow(() -> v.requireScriptsWellFormed(tx, ws));
    assertDoesNotThrow(
        () -> v.requireScriptsWellFormed(tx, ws), "the cached admission judgement is reused");
  }

  @Test
  void sameTransactionWithAnotherWitnessIsJudgedAgain() {
    LedgerValidator v = validator();
    Transaction tx = tx();
    assertDoesNotThrow(() -> v.requireScriptsWellFormed(tx, witnesses()));
    assertThrows(
        ValidationException.class,
        () -> v.requireScriptsWellFormed(tx, witnesses(garbageScript())),
        "the cache key includes the witness reference");
  }

  @Test
  void anotherTransactionWithTheSameWitnessIsJudgedAgain() {
    LedgerValidator v = validator();
    WitnessSet ws = witnesses();
    assertDoesNotThrow(() -> v.requireScriptsWellFormed(tx(), ws));
    Transaction withBadReference = tx(output(garbageScript()));
    assertThrows(
        ValidationException.class,
        () -> v.requireScriptsWellFormed(withBadReference, ws),
        "the cache key includes the transaction reference");
  }
}
