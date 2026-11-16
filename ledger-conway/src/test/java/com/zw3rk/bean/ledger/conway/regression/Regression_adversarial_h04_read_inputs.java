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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** H-04: one spending-plus-reference read set drives validation and every mempool replay path. */
final class Regression_adversarial_h04_read_inputs {

  @Test
  void missingPlainReferenceInputIsRejectedButAnExistingReferenceStaysLive() {
    Transaction.Input spend = input(1);
    Transaction.Input reference = input(2);
    Map<Transaction.Input, UtxoEntry> tip = tip(spend, reference);
    Transaction tx = tx(3, spend, List.of(reference));

    LedgerValidator valid = new LedgerValidator(new HashMap<>(tip));
    valid.applyTransaction(tx, noWits());

    tip.remove(reference);
    LedgerValidator missing = new LedgerValidator(tip);
    assertThrows(
        ValidationException.class,
        () -> missing.applyTransaction(tx, noWits()),
        "reference-input existence is phase-1 even when no script uses the input");
  }

  @Test
  void adoptedTipInvalidationDropsATransactionWhoseReferenceDisappears() {
    Transaction.Input spend = input(4);
    Transaction.Input reference = input(5);
    Map<Transaction.Input, UtxoEntry> live = tip(spend, reference);
    Mempool mempool = new Mempool(live, null, -1, 1 << 20);
    assertTrue(mempool.add(wrap(tx(6, spend, List.of(reference)))));

    live.remove(reference);
    mempool.revalidate();
    assertEquals(0, mempool.size(), "incremental rebuild uses the common read-input set");
  }

  @Test
  void packedSubsetMustCarryAReferenceInputProducer() {
    Transaction.Input chainSpend = input(7);
    Mempool.Tx producer = wrap(tx(8, chainSpend, List.of()));
    Transaction.Input produced = new Transaction.Input(producer.transaction().txId(), 0);
    Mempool.Tx consumer = wrap(tx(9, input(10), List.of(produced)));
    List<Mempool.Tx> held = List.of(producer, consumer);

    assertFalse(
        Mempool.retainForgeable(held, List.of(consumer), null).contains(consumer),
        "a packed reference dependency cannot outlive its omitted producer");
    assertEquals(
        held,
        Mempool.retainForgeable(held, held, null),
        "valid packed reference traffic remains forgeable when the producer is present");
  }

  private static Mempool.Tx wrap(Transaction tx) {
    return MempoolTxs.of(tx, noWits());
  }

  private static WitnessSet noWits() {
    return new WitnessSet(List.of());
  }

  private static Transaction tx(int tag, Transaction.Input spend, List<Transaction.Input> refs) {
    return new Transaction(
        Blake2b.hash256(new byte[] {(byte) tag}),
        List.of(spend),
        List.of(new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.noCredential(), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        refs,
        -1,
        -1,
        List.of(),
        List.of());
  }

  private static Map<Transaction.Input, UtxoEntry> tip(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (Transaction.Input input : inputs) {
      tip.put(input, UtxoEntry.ofCoin(1_000));
    }
    return tip;
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
