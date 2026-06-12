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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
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
 * CONS-2: phase-1 validation of an adopted block's transactions against the live UTxO. A block
 * whose tx spends a non-existent input (e.g. a fabricated/double-spending block from a malicious
 * peer) is a divergence; a block of valid txs is not.
 */
final class BlockValidatorTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A script-locked output (header 0x10) — spendable without a vkey witness, to focus on inputs.
   */
  private static Transaction.Output out(long coin) {
    return new Transaction.Output(filled(29, 0x10), Transaction.Value.ada(coin));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  @Test
  void agreesWithABlockOfValidTransactions() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(a, UtxoEntry.ofCoin(1000));
    Transaction tx =
        new Transaction(Blake2b.hash256(new byte[] {1}), List.of(a), List.of(out(1000)), 0);

    BlockValidator validator = new BlockValidator(live, null, -1);
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));
    assertEquals(
        List.of(), validator.divergences(10, body), "a block of valid txs has no divergence");
    assertTrue(validator.check(10, body));
  }

  @Test
  void flagsABlockSpendingANonExistentInput() {
    // A fabricated block: its tx spends an input not in the UTxO (a double-spend / invented input).
    Transaction.Input ghost = new Transaction.Input(filled(32, 0xFF), 0);
    Transaction tx =
        new Transaction(Blake2b.hash256(new byte[] {2}), List.of(ghost), List.of(out(1000)), 0);
    BlockValidator monitor = new BlockValidator(new HashMap<>(), null, -1);
    ConwayBlockBody body = new ConwayBlockBody(List.of(blockTx(tx)));

    // Monitor mode: detected but adoption is allowed (returns false = diverged, does not throw).
    assertEquals(1, monitor.divergences(10, body).size());
    assertFalse(monitor.check(10, body));

    // Enforce mode: the same block is rejected.
    BlockValidator enforcing = new BlockValidator(new HashMap<>(), null, -1, true);
    assertThrows(ValidationException.class, () -> enforcing.check(10, body));
  }

  @Test
  void doesNotMutateTheLiveView() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(a, UtxoEntry.ofCoin(1000));
    Transaction tx =
        new Transaction(Blake2b.hash256(new byte[] {3}), List.of(a), List.of(out(1000)), 0);

    BlockValidator validator = new BlockValidator(live, null, -1);
    validator.divergences(10, new ConwayBlockBody(List.of(blockTx(tx))));
    assertTrue(live.containsKey(a), "validation must not spend the input from the live view");
    assertEquals(1, live.size(), "validation must not mutate the live view");
  }
}
