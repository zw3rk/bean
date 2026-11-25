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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;

/**
 * F4: the mempool capacity-back-pressure admission core ({@code
 * -Dcardano.bean.mempool.capacityBackpressure}, wired by {@code MempoolBoot} from {@code
 * FullNodeMain#overriddenMempoolCapacityBackpressure}, default OFF). When armed a full mempool
 * never evicts and never refuses for space: a valid candidate that does not fit parks
 * off-monitor until a removal frees room, then is re-judged from scratch.
 *
 * <p>Tx universe mirrors {@link MempoolTxCountCapTest}: single-input/single-output, ada-only,
 * fee-0, spending a no-credential base output into a spender-signed output — no vkey-ring or
 * ledger-state setup beyond the base map, keeping the tests focused on the wait/wake contract.
 */
final class MempoolCapacityBackpressureTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A standalone Conway tx {@code [body, wits, true, null]} spending {@code input} (coin to
   * coin) into the spender address — the next tx in a chain signs with the same key, but every
   * tx here spends its own base input so each is independently valid.
   */
  private static byte[] standaloneTx(Transaction.Input input, long coin) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(MempoolTxs.spenderAddress())
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2) // fee
            .writeUInt(0)
            .toByteArray();
    byte[] wits = MempoolTxs.spenderWitnessSet(rawBody);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txidOf(byte[] cbor) {
    return Mempool.Tx.decode(cbor).transaction().txId();
  }

  private static String hexOf(byte[] cbor) {
    return HEX.formatHex(txidOf(cbor));
  }

  private static void awaitTrue(BooleanSupplier cond, long timeoutMs, String what)
      throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() >= deadline) {
        fail("timed out waiting: " + what);
      }
      Thread.sleep(5);
    }
  }

  /** Records every F5 removal batch (locli-visible as {@code Mempool.RemoveTxs}). */
  private static final class Recording implements Mempool.MempoolCountTrace {
    final List<List<byte[]>> removedBatches = Collections.synchronizedList(new ArrayList<>());
    int removedCalls;

    @Override
    public synchronized void removed(List<byte[]> txIds, long numTxs, long bytes) {
      removedCalls++;
      removedBatches.add(List.copyOf(txIds));
    }
  }

  private static List<String> removedHexes(Recording rec) {
    List<String> out = new ArrayList<>();
    for (List<byte[]> batch : rec.removedBatches) {
      for (byte[] id : batch) {
        out.add(HEX.formatHex(id));
      }
    }
    return out;
  }

  /**
   * Flag ON: a chain of txs totaling over the count cap is fully admitted IN ORDER with ZERO
   * evictions as block-drain confirms free room — every removal batch is exactly a test drain.
   */
  @Test
  void overCapacityChainAdmittedInOrderWithZeroEvictionsAsBlocksDrain() throws Exception {
    int cap = 3;
    int total = 6;
    List<byte[]> txs = new ArrayList<>(total);
    List<String> ids = new ArrayList<>(total);
    for (int i = 0; i < total; i++) {
      byte[] tx = standaloneTx(new Transaction.Input(filled(32, 0x40 + i), 0), 1000);
      txs.add(tx);
      ids.add(HEX.formatHex(txidOf(tx)));
    }
    Mempool mempool = Mempool.witnessesValid(10L * txs.get(0).length);
    mempool.setMaxTxCount(cap);
    mempool.setCapacityBackpressure(true);
    mempool.setBackpressureWaitMillis(30_000); // backstop: a bug rejects, never hangs the suite
    Recording rec = new Recording();
    mempool.setCountTrace(rec);

    List<Mempool.Result> results = Collections.synchronizedList(new ArrayList<>());
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread admitter =
        new Thread(
            () -> {
              try {
                for (byte[] tx : txs) {
                  results.add(mempool.admit(tx));
                }
              } catch (Throwable t) {
                failure.set(t);
              }
            });
    admitter.start();
    try {
      // The first `cap` admits land; the next one cannot complete (valid, pool full) so it
      // parks. The sleep lets the in-flight attempt reach the park.
      awaitTrue(
          () -> mempool.size() == cap && results.size() == cap, 10_000, "pool did not fill");
      Thread.sleep(300);
      assertTrue(admitter.isAlive(), "over-cap admit should be parked waiting for space");

      // Drain in admission order; each block-drain confirm releases exactly one parked admit.
      for (int i = 0; i < total - cap; i++) {
        mempool.pruneConfirmed(List.of(txidOf(txs.get(i))), 100 + i);
        int want = cap + 1 + i;
        awaitTrue(() -> results.size() == want, 10_000, "drain did not release a waiter");
        if (want < total) {
          Thread.sleep(200);
          assertTrue(admitter.isAlive(), "next over-cap admit should be parked");
        }
      }
      admitter.join(30_000);
      assertFalse(admitter.isAlive(), "admitter did not finish after the drains");

      assertEquals(null, failure.get(), "admitter thread failed");
      assertEquals(total, results.size(), "every tx admitted exactly once");
      for (int i = 0; i < total; i++) {
        assertInstanceOf(
            Mempool.Accepted.class, results.get(i), "tx " + i + " must be accepted, not shed");
        assertEquals(
            ids.get(i),
            HEX.formatHex(((Mempool.Accepted) results.get(i)).txId()),
            "admission order");
      }

      // ZERO evictions: every removal batch is exactly one test drain, in drain order.
      assertEquals(total - cap, rec.removedCalls, "one removal batch per block-drain confirm");
      assertEquals(ids.subList(0, total - cap), removedHexes(rec), "only drained txs removed");

      assertEquals(cap, mempool.size(), "pool rests at the cap");
      for (int i = 0; i < total - cap; i++) {
        assertFalse(mempool.hasTx(txidOf(txs.get(i))), "drained tx is gone");
      }
      for (int i = total - cap; i < total; i++) {
        assertTrue(mempool.hasTx(txidOf(txs.get(i))), "tail tx is held");
      }
    } finally {
      mempool.shutdown();
      admitter.join(5_000);
    }
  }

  /**
   * Flag ON: a ledger-invalid tx (double-spend of a held tx) is rejected PROMPTLY while another
   * waiter stays parked — validity is judged before any wait, and the wait ends by drain, not
   * by the invalid tx consuming space. Every wait is bounded so the suite cannot hang.
   */
  @Test
  void ledgerInvalidTxRejectedPromptlyWhileWaiterParked() throws Exception {
    Transaction.Input inA = new Transaction.Input(filled(32, 0xA1), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0xA2), 0);
    Transaction.Input inGhost = new Transaction.Input(filled(32, 0xA3), 0); // absent from base
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(inA, UtxoEntry.ofCoin(1000));
    base.put(inB, UtxoEntry.ofCoin(1000));
    byte[] txA = standaloneTx(inA, 1000);
    byte[] txB = standaloneTx(inB, 1000);
    // Spends an input absent from the ledger: ledger-INVALID (BadInputsUTxO), distinct from txA.
    byte[] txBad = standaloneTx(inGhost, 1000);

    Mempool mempool = new Mempool(new HashMap<>(base), null, -1, 10L * txA.length);
    mempool.setMaxTxCount(1);
    mempool.setCapacityBackpressure(true);
    mempool.setBackpressureWaitMillis(30_000); // backstop: a bug rejects, never hangs the suite

    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA), "pool now full at cap 1");

    AtomicReference<Mempool.Result> waiterResult = new AtomicReference<>();
    AtomicReference<Throwable> waiterFailure = new AtomicReference<>();
    Thread waiter =
        new Thread(
            () -> {
              try {
                waiterResult.set(mempool.admit(txB));
              } catch (Throwable t) {
                waiterFailure.set(t);
              }
            });
    waiter.start();
    try {
      Thread.sleep(300); // let the valid waiter reach its park (it cannot complete: pool full)
      assertTrue(waiter.isAlive(), "valid over-cap admit should be parked waiting for space");

      long startNanos = System.nanoTime();
      Mempool.Result bad = mempool.admit(txBad);
      long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);
      assertInstanceOf(Mempool.Rejected.class, bad, "ledger-invalid tx must reject, not wait");
      String reason = ((Mempool.Rejected) bad).reason();
      assertFalse(reason.contains("timed out"), "must be a ledger reject, not a wait timeout");
      assertFalse(
          reason.contains("shutting down"), "must be a ledger reject, not a shutdown reject");
      assertTrue(elapsedMs < 10_000, "invalid tx rejected promptly while a waiter stayed parked");
      assertTrue(waiter.isAlive(), "waiter still parked; the invalid tx consumed no space");
      assertEquals(1, mempool.size(), "pool unchanged by the rejected tx");

      // The drain releases the parked waiter, which then admits normally.
      mempool.pruneConfirmed(List.of(txidOf(txA)), 100);
      waiter.join(30_000);
      assertFalse(waiter.isAlive(), "waiter did not finish after the drain");
      assertEquals(null, waiterFailure.get(), "waiter thread failed");
      assertInstanceOf(Mempool.Accepted.class, waiterResult.get(), "waiter admitted after drain");
      assertEquals(HEX.formatHex(txidOf(txB)), HEX.formatHex(((Mempool.Accepted) waiterResult.get()).txId()));
      assertTrue(mempool.hasTx(txidOf(txB)), "waited tx is held");
    } finally {
      mempool.shutdown();
      waiter.join(5_000);
    }
  }

    /** Pool at cap 1 holding {@code txA}; {@code txB} is a second independent valid candidate. */
  private static Mempool fullPool(byte[] txA, Transaction.Input inA, Transaction.Input inB) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(inA, UtxoEntry.ofCoin(1000));
    base.put(inB, UtxoEntry.ofCoin(1000));
    Mempool mempool = new Mempool(new HashMap<>(base), null, -1, 10L * txA.length);
    mempool.setMaxTxCount(1);
    mempool.setCapacityBackpressure(true);
    // Deliberately NO setBackpressureWaitMillis: the production default (untimed park).
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA), "pool now full at cap 1");
    return mempool;
  }

  /**
   * Default (untimed) wait: a parked admit must be released by a drain and re-judged. Regression:
   * the untimed branch looped back into await() after the signal and only ever ended at shutdown.
   */
  @Test
  void untimedParkIsReleasedByDrainAndAdmits() throws Exception {
    Transaction.Input inA = new Transaction.Input(filled(32, 0xB1), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0xB2), 0);
    byte[] txA = standaloneTx(inA, 1000);
    byte[] txB = standaloneTx(inB, 1000);
    Mempool mempool = fullPool(txA, inA, inB);
    assertEquals(0, mempool.backpressureWaitMillis(), "default wait must be untimed");

    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<Mempool.Result> parked = exec.submit(() -> mempool.admit(txB));
      Thread.sleep(300); // let it reach the park
      assertFalse(parked.isDone(), "over-cap admit should be parked");
      mempool.pruneConfirmed(List.of(txidOf(txA)), 100);
      try {
        assertInstanceOf(
            Mempool.Accepted.class, parked.get(5, TimeUnit.SECONDS), "parked admit re-judged");
      } finally {
        mempool.shutdown();
      }
      assertTrue(mempool.hasTx(txidOf(txB)), "waited tx is held");
    }
  }

  /**
   * Lost wakeup: the drain lands after the monitor-held "no space" verdict but before the park
   * begins (forced through the test seam). The untimed park must notice the moved generation and
   * re-judge instead of waiting for a signal that already fired.
   */
  @Test
  void drainBetweenVerdictAndParkIsNotLost() throws Exception {
    Transaction.Input inA = new Transaction.Input(filled(32, 0xC1), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0xC2), 0);
    byte[] txA = standaloneTx(inA, 1000);
    byte[] txB = standaloneTx(inB, 1000);
    Mempool mempool = fullPool(txA, inA, inB);
    mempool.beforeParkHook =
        () -> {
          mempool.beforeParkHook = null;
          mempool.pruneConfirmed(List.of(txidOf(txA)), 100); // signal fires before the await
        };
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<Mempool.Result> admit = exec.submit(() -> mempool.admit(txB));
      try {
        assertInstanceOf(Mempool.Accepted.class, admit.get(5, TimeUnit.SECONDS), "wakeup was lost");
      } finally {
        mempool.shutdown();
      }
    }
  }

  /** Shutdown still ends an untimed park with the shutdown reject. */
  @Test
  void shutdownEndsUntimedPark() throws Exception {
    Transaction.Input inA = new Transaction.Input(filled(32, 0xD1), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0xD2), 0);
    byte[] txA = standaloneTx(inA, 1000);
    byte[] txB = standaloneTx(inB, 1000);
    Mempool mempool = fullPool(txA, inA, inB);
    try (ExecutorService exec = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<Mempool.Result> parked = exec.submit(() -> mempool.admit(txB));
      Thread.sleep(300);
      assertFalse(parked.isDone(), "over-cap admit should be parked");
      mempool.shutdown();
      Mempool.Result r = parked.get(5, TimeUnit.SECONDS);
      assertInstanceOf(Mempool.Rejected.class, r);
      assertTrue(((Mempool.Rejected) r).reason().contains("shutting down"), r.toString());
    }
  }
}
