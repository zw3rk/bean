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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The mempool change-signal ({@code changeVersion}/{@code awaitChange}) that replaces the
 * TxSubmission2 / N2C polling: a waiter must wake the instant a tx is accepted (no poll latency),
 * and must time out (not hang) when the mempool stays idle. Mirrors storage {@code
 * ChainDb.awaitTipChange}.
 */
final class MempoolAwaitChangeTest {

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  private static Mempool.Tx tx(byte[] txId, List<Transaction.Input> inputs, long coin) {
    Transaction t = new Transaction(txId, inputs, List.of(out(coin)), 0);
    return new Mempool.Tx(t, new WitnessSet(List.of()), 100);
  }

  private static Transaction.Output out(long coin) {
    byte[] noCredential = new byte[29];
    java.util.Arrays.fill(noCredential, (byte) 0x80);
    return new Transaction.Output(noCredential, Transaction.Value.ada(coin));
  }

  private static Mempool relaxedTipMempool(Transaction.Input a, long coin) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(a, UtxoEntry.ofCoin(coin));
    return new Mempool(tip, null, -1, 1 << 20);
  }

  @Test
  @DisplayName("awaitChange wakes immediately when a tx is accepted (no poll latency)")
  void wakesOnAccept() throws InterruptedException {
    Transaction.Input a = new Transaction.Input(id(0), 0);
    Mempool mempool = relaxedTipMempool(a, 1000);

    long v0 = mempool.changeVersion();
    CountDownLatch awaiting = new CountDownLatch(1);
    AtomicLong elapsedMillis = new AtomicLong(-1);

    Thread waiter =
        new Thread(
            () -> {
              awaiting.countDown();
              long start = System.nanoTime();
              mempool.awaitChange(v0, Duration.ofSeconds(10));
              elapsedMillis.set((System.nanoTime() - start) / 1_000_000L);
            });
    waiter.start();
    assertTrue(awaiting.await(2, TimeUnit.SECONDS), "waiter started");
    Thread.sleep(50); // let the waiter park in wait()

    assertTrue(mempool.add(tx(id(1), List.of(a), 1000)), "tx accepted");

    waiter.join(8000);
    assertTrue(elapsedMillis.get() >= 0, "waiter returned");
    assertTrue(
        elapsedMillis.get() < 8000,
        "waiter woke via notify, not its 10s timeout (elapsed=" + elapsedMillis.get() + "ms)");
    assertTrue(mempool.changeVersion() > v0, "changeVersion advanced on accept");
  }

  @Test
  @DisplayName("awaitChange times out (does not hang) when the mempool stays idle")
  void timesOutWhenIdle() {
    Transaction.Input a = new Transaction.Input(id(0), 0);
    Mempool mempool = relaxedTipMempool(a, 1000);

    long v = mempool.changeVersion();
    long start = System.nanoTime();
    mempool.awaitChange(v, Duration.ofMillis(200));
    long elapsed = (System.nanoTime() - start) / 1_000_000L;

    assertTrue(elapsed >= 150, "waited about the timeout (elapsed=" + elapsed + "ms)");
    assertTrue(elapsed < 5000, "returned at the timeout, did not hang (elapsed=" + elapsed + "ms)");
  }

  @Test
  @DisplayName("awaitChange returns at once when the version already advanced")
  void returnsImmediatelyWhenAlreadyChanged() {
    Transaction.Input a = new Transaction.Input(id(0), 0);
    Mempool mempool = relaxedTipMempool(a, 1000);

    long v0 = mempool.changeVersion();
    assertTrue(mempool.add(tx(id(1), List.of(a), 1000)), "tx accepted");

    long start = System.nanoTime();
    mempool.awaitChange(v0, Duration.ofSeconds(10));
    long elapsed = (System.nanoTime() - start) / 1_000_000L;
    assertTrue(
        elapsed < 2000,
        "returned immediately, version already differs (elapsed=" + elapsed + "ms)");
  }
}
