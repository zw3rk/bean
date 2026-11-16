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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * HC29: {@link Mempool.Tx} had a validation-only constructor {@code (Transaction, WitnessSet, int)}
 * that left the raw parts {@code null}, and admission skipped the fee and size rule (upstream
 * {@code feesOK}, unconditional in Babbage {@code Rules/Utxo.hs}), the auxiliary-data hash and the
 * script-integrity check for such a candidate. Only tests built one, so those tests never ran the
 * three rules. The constructor is gone; every constructor takes the raw parts.
 */
final class Regression_hc29_no_validation_only_mempool_tx {

  /** (-) The validation-only shape does not come back. */
  @Test
  void theValidationOnlyConstructorIsGone() {
    for (Constructor<?> c : Mempool.Tx.class.getDeclaredConstructors()) {
      assertFalse(
          Arrays.equals(
              c.getParameterTypes(),
              new Class<?>[] {Transaction.class, WitnessSet.class, int.class}),
          "Mempool.Tx(Transaction, WitnessSet, int) must not exist: it skipped feesOK");
    }
  }

  /** (-) Every constructor takes the raw body, so no construction path omits it by shape. */
  @Test
  void everyConstructorTakesTheRawParts() {
    for (Constructor<?> c : Mempool.Tx.class.getDeclaredConstructors()) {
      List<Class<?>> params = Arrays.asList(c.getParameterTypes());
      assertTrue(params.size() >= 8, "a constructor without the raw parts: " + c);
      assertEquals(byte[].class, params.get(2), "the third parameter is the raw body: " + c);
    }
  }

  /**
   * (-) A Tx with a null raw body cannot be constructed through any constructor arity, so none can
   * reach mempool.add / readd / admit, where feesOK, the aux-hash and the script-integrity check
   * would otherwise have been skipped.
   */
  @Test
  void aNullRawBodyIsRefusedAtConstruction() {
    Transaction t = payment(new Transaction.Input(filled(32, 0x0A), 0), FEE);
    WitnessSet ws = new WitnessSet(List.of());
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> new Mempool.Tx(t, ws, null, null, null, null, true, 42));
    assertTrue(e.getMessage().contains("raw transaction body"), e.getMessage());
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Mempool.Tx(
                t,
                ws,
                null,
                null,
                null,
                null,
                true,
                42,
                LedgerValidator.WithdrawalRule.EXACT_DRAIN));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new Mempool.Tx(
                t,
                ws,
                null,
                null,
                null,
                null,
                true,
                42,
                LedgerValidator.WithdrawalRule.EXACT_DRAIN,
                List.of(),
                null));
  }

  /** (+) Control: the same parts with real raw bytes construct and are admitted by feesOK. */
  @Test
  void aRealRawBodyConstructsAndIsAdmitted() {
    Transaction.Input in = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool.Tx real = MempoolTxs.of(payment(in, FEE));
    assertTrue(real.rawBody().length > 0);
    assertTrue(feeMempool(in).add(real));
  }

  /** (-) A candidate built as the tests now build it runs feesOK: an underpaying one is refused. */
  @Test
  void aCandidateWithItsBytesIsJudgedByFeesOk() {
    Transaction.Input in = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = feeMempool(in);
    Mempool.Tx underpaid = MempoolTxs.of(payment(in, 0));

    assertFalse(mempool.add(underpaid), "fee 0 is below minFeeA * size + minFeeB");
    assertEquals(0, mempool.size());
  }

  /** (+) ...and the same payment with an adequate fee is admitted. */
  @Test
  void aCandidatePayingTheMinimumFeeIsAdmitted() {
    Transaction.Input in = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = feeMempool(in);
    Mempool.Tx paid = MempoolTxs.of(payment(in, FEE));

    assertTrue(mempool.add(paid), "a fee above the minimum is admitted");
    assertEquals(1, mempool.size());
  }

  private static final long INPUT_COIN = 10_000_000L;
  private static final long FEE = 1_000_000L;

  private static Mempool feeMempool(Transaction.Input in) {
    return new Mempool(
        Map.of(in, UtxoEntry.ofCoin(INPUT_COIN)), new ProtocolParams(44, 155_381), -1, 1 << 20);
  }

  /** Spends {@code in} to a no-credential output, paying {@code fee}; value conserved. */
  private static Transaction payment(Transaction.Input in, long fee) {
    return new Transaction(
        new byte[32],
        List.of(in),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(INPUT_COIN - fee))),
        fee);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
