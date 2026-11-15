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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression: ADA value conservation must use range-exact arithmetic, so a coin sum that overflows
 * {@code int64} cannot silently wrap to a false balance and be <em>accepted</em>.
 *
 * <p>On the wire a coin is {@code uint} (CDDL {@code coin = uint}, the full {@code [0, 2^64-1]}),
 * but bean carries coins as Java {@code long}. cardano-ledger's {@code Coin} is an unbounded {@code
 * Integer}, so the node computes the true sum and rejects an out-of-range one. The original
 * conservation check summed in {@code long}, which wraps mod 2^64: a crafted multi-output
 * transaction whose output coins total {@code 2^64 + consumed} wraps {@code produced} back to
 * exactly {@code consumed}, so {@code consumed == produced} held and bean <b>accepted a transaction
 * that mints ~2^64 lovelace from nothing</b> — an accept-what-the-node-rejects consensus divergence
 * on adversarial network input (latent while phase-1 was monitor-mode; load-bearing once
 * enforcement flips, the M6/G3 gate).
 *
 * <p>Here two {@code Long.MAX_VALUE} outputs plus a small third sum to {@code 2^64 + 1_170_000}; a
 * {@code long} accumulator wraps that to {@code 1_170_000}, matching the single {@code 1_170_000}
 * input. The transaction passes every other check (the input has no credential, so no witness is
 * required; {@code pparams == null} skips the fee/size/min-UTxO rules), isolating the conservation
 * decision. bean must reject it, exactly as cardano-node does. Fails (the tx is wrongly applied)
 * before the unsigned/exact-arithmetic fix in {@code LedgerValidator.requireValueConservation}.
 */
final class Regression_value_conservation_coin_overflow {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(coin));
  }

  @Test
  void overflowingCoinSumIsRejectedNotWrappedToBalance() {
    long consumed = 1_170_000L;
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);

    // produced = MAX + MAX + (consumed + 2) + fee(0).
    //   true:  (2^63-1) + (2^63-1) + (consumed+2) = 2^64 + consumed   → node rejects
    //   long:  wraps mod 2^64 to exactly `consumed`                   → old bean falsely balanced
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {0x6F}),
            List.of(spent),
            List.of(output(Long.MAX_VALUE), output(Long.MAX_VALUE), output(consumed + 2)),
            0);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(consumed)); // no credential ⇒ no witness required
    LedgerValidator validator = new LedgerValidator(utxo);

    assertThrows(
        ValidationException.class,
        () -> validator.applyTransaction(tx, new WitnessSet(List.of())),
        "a coin sum that overflows int64 must be rejected, never silently wrapped to balance");
    assertTrue(validator.contains(spent), "a rejected tx must not mutate the UTxO");
  }
}
