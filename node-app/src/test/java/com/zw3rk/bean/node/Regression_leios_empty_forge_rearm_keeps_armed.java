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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/**
 * Defect A (the leios empty-forge investigation, 2026-07-16): the forge's empty-body decision is
 * gated on {@link Mempool#isFullValidationEnabled()} inside {@link
 * ProducerWiring#forgeableMempoolSnapshot}. Once the from-genesis producer's mempool is armed it
 * must <b>stay armed</b> — a re-arm ({@code setFullValidation}) or a governance pparams update
 * ({@code setProtocolParams}) must never silently drop it back to relaxed, or the forge would emit
 * empty bodies over a held, forge-safe mempool.
 *
 * <p>Pins the invariant: an armed mempool holding txs always feeds the forge its held set (no
 * relaxed fail-closed, {@code warned=false}); and that survives a re-arm and a pparams update. (In
 * the composition root the mempool is armed once, before the producer starts, and this is the
 * mutation surface that could reintroduce a relaxed-at-forge state.) The package-private {@link
 * ProducerWiring} forces this test into the {@code com.zw3rk.bean.node} package, alongside
 * {@code Regression_wp10_armed_chained_txs_forge_pipeline}.
 */
final class Regression_leios_empty_forge_rearm_keeps_armed {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output out(long coin) {
    return new Transaction.Output(filled(29, 0x80), Transaction.Value.ada(coin));
  }

  private static Mempool.Tx tx(byte[] id, List<Transaction.Input> inputs, long coin) {
    Transaction t = new Transaction(id, inputs, List.of(out(coin)), 0);
    return new Mempool.Tx(t, new WitnessSet(List.of()), 120);
  }

  private static Map<Transaction.Input, UtxoEntry> baseWith(Transaction.Input a, long coin) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(a, UtxoEntry.ofCoin(coin));
    return base;
  }

  @Test
  void armedMempoolWithTxsAlwaysPacks_andStaysArmedAcrossReArmAndPparamsUpdate() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    Mempool mempool = new Mempool(baseWith(a, 10_000_000), new ProtocolParams(0, 0), 0, 1 << 20);
    assertTrue(mempool.isFullValidationEnabled(), "armed at construction");
    assertTrue(mempool.add(tx(Blake2b.hash256(new byte[] {1}), List.of(a), 10_000_000)));

    AtomicBoolean warned = new AtomicBoolean();
    List<Mempool.Tx> snap = ProducerWiring.forgeableMempoolSnapshot(mempool, warned);
    assertEquals(1, snap.size(), "an armed mempool feeds the forge its held txs");
    assertFalse(warned.get(), "no relaxed-mempool fail-closed on an armed mempool");

    // A re-arm (the LF-7 / #186 upgrade path) must KEEP it armed and retain the held tx.
    mempool.setFullValidation(baseWith(a, 10_000_000), new ProtocolParams(0, 0), 0);
    assertTrue(mempool.isFullValidationEnabled(), "still armed after a re-arm");
    assertEquals(
        1,
        ProducerWiring.forgeableMempoolSnapshot(mempool, warned).size(),
        "the held tx survives the re-arm and still feeds the forge");

    // A governance pparams update must not disarm (pparams stays non-null).
    mempool.setProtocolParams(new ProtocolParams(44, 155_381));
    assertTrue(mempool.isFullValidationEnabled(), "still armed after a pparams update");
    assertFalse(warned.get(), "never fell back to relaxed across arm → re-arm → pparams update");
  }
}
