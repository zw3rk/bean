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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS20 High 1. Upstream {@code allInputs = spend ∪ collateral ∪ reference} must be in the UTxO
 * (Babbage {@code Utxo.hs}). The adopt path watched only {@code readInputs()} (spend ∪ reference),
 * so a block that spent a held transaction's collateral left it in the pool on both the R1 fast
 * path and the full incremental path, and the forge could still sign it.
 */
final class Regression_ws22_chain_spent_collateral {

  private static final long COIN = 2_000_000L;

  @Test
  void fastPathTripsAndDropsWhenABlockSpendsCollateral() {
    Map<Transaction.Input, UtxoEntry> base = base();
    Mempool mempool = pool(base);
    mempool.setRevalNoopDetector(true);
    mempool.setCurrentSlot(10);
    Mempool.Tx held = heldTx();
    Mempool.Tx bystander = bystander();
    assertTrue(mempool.add(held), "collateral resolves at admission");
    assertTrue(mempool.add(bystander), "bystander admits");

    Transaction.Input collateral = held.transaction().collateral().inputs().get(0);
    base.remove(collateral);
    long passes = mempool.revalidationPasses();
    byte[] foreign = filled(32, 0x99);
    mempool.pruneConfirmed(List.of(foreign), List.of(collateral), 11);

    assertEquals(passes + 1, mempool.revalidationPasses(), "a collateral spend must trip R1");
    assertFalse(mempool.hasTx(held.transaction().txId()), "the held tx is dropped");
    assertTrue(mempool.hasTx(bystander.transaction().txId()), "an untouched tx stays");
    assertTrue(
        mempool.forgeSnapshot().stream()
            .noneMatch(tx -> Arrays.equals(tx.transaction().txId(), held.transaction().txId())),
        "the dropped tx is not forge-eligible");
  }

  @Test
  void fullPathDropsWhenABlockSpendsCollateral() {
    Map<Transaction.Input, UtxoEntry> base = base();
    Mempool mempool = pool(base);
    mempool.setCurrentSlot(10);
    Mempool.Tx held = heldTx();
    assertTrue(mempool.add(held), "collateral resolves at admission");

    base.remove(held.transaction().collateral().inputs().get(0));
    mempool.revalidate();

    assertEquals(0, mempool.size(), "the full incremental path drops the tx");
    assertTrue(mempool.forgeSnapshot().isEmpty(), "nothing collateral-spent stays forge-eligible");
  }

  private static Mempool pool(Map<Transaction.Input, UtxoEntry> base) {
    return new Mempool(base, null, -1, 1 << 20);
  }

  private static Map<Transaction.Input, UtxoEntry> base() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(input(0x01), UtxoEntry.ofCoin(COIN));
    base.put(input(0x02), UtxoEntry.ofCoin(COIN));
    base.put(input(0x03), UtxoEntry.ofCoin(COIN));
    return base;
  }

  /** Spends input 1. Pledges input 2 as collateral and does not spend it. */
  private static Mempool.Tx heldTx() {
    return tx(0x11, input(0x01), input(0x02));
  }

  private static Mempool.Tx bystander() {
    return tx(0x12, input(0x03), null);
  }

  private static Mempool.Tx tx(int id, Transaction.Input spend, Transaction.Input collateral) {
    Transaction.Collateral pledged =
        collateral == null
            ? Transaction.Collateral.NONE
            : new Transaction.Collateral(List.of(collateral), null, 0);
    Transaction body =
        new Transaction(
            filled(32, id),
            List.of(spend),
            List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(COIN))),
            0L,
            0L,
            0L,
            Certificates.NONE,
            pledged);
    return new Mempool.Tx(body, new WitnessSet(List.of()), 200);
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(filled(32, b), 0);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
