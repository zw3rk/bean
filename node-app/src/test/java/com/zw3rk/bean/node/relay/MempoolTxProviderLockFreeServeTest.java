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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Piece C (lode/plan/leios-adopt-throughput-under-load.md §"serve N2N TxSubmission2 from the
 * lock-free snapshot", acceptance predicate 4): the N2N {@code TxSubmission2} serve path ({@link
 * MempoolTxProvider#entriesFrom}) must read the mempool's lock-free published views ({@link
 * Mempool#serveSnapshot()} / {@link Mempool#isLocalOriginLockFree(byte[])}) instead of the {@code
 * synchronized} {@link Mempool#snapshot()} / {@link Mempool#isLocalOrigin(byte[])} — so under a
 * large mempool the adopt-path revalidate (which holds the mempool monitor for an {@code
 * O(mempool)} rescan — RCA §1.1/§1.2) never stalls tx diffusion to peers, and a peer's serve round
 * never delays the adopt path either. Mirrors the T22 lock-free forge-snapshot tests ({@code
 * MempoolLockFreeSnapshotTest} in {@code ledger-conway}).
 */
final class MempoolTxProviderLockFreeServeTest {

  private static byte[] id(int n) {
    return Blake2b.hash256(ByteBuffer.allocate(4).putInt(n).array());
  }

  /**
   * A distinct standalone-CBOR-backed tx spending base input {@code id(n)} — decoded (not the raw
   * validation-only {@code Tx} constructor), so it carries real bytes and {@link
   * Mempool.Tx#standaloneCbor()} is present. {@code entriesFrom} requires standalone bytes to serve
   * an entry (the wire announce needs the CBOR to send), so the serve-path tests must seed
   * decodable txs, not validation-only ones (unlike the T22 forge-snapshot tests, which never route
   * through {@code entriesFrom}).
   */
  private static Mempool.Tx tx(int n) {
    return Mempool.Tx.decode(standaloneTx(id(n)));
  }

  /** A minimal standalone Conway tx {@code [body, empty-wits, isValid=true, aux=null]}. */
  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray(); // no witnesses to check
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  @DisplayName("entriesFrom() serves lock-free while a writer holds the mempool monitor")
  void entriesFromDoesNotBlockWhileTheMonitorIsHeld() throws Exception {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    assertTrue(mempool.add(tx(1)), "seed tx accepted");
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);

    CountDownLatch monitorHeld = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    // Hold the mempool's monitor on a helper thread — the SAME monitor every synchronized
    // admit/remove/snapshot uses — standing in for the adopt path's revalidate parked mid-rescan.
    Thread holder =
        new Thread(
            () -> {
              synchronized (mempool) {
                monitorHeld.countDown();
                try {
                  release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                  Thread.currentThread().interrupt();
                }
              }
            },
            "monitor-holder");
    holder.start();
    assertTrue(monitorHeld.await(2, TimeUnit.SECONDS), "helper acquired the monitor");

    // Baseline: a synchronized read from another thread MUST block while the monitor is held.
    AtomicBoolean syncReadDone = new AtomicBoolean(false);
    Thread syncReader =
        new Thread(
            () -> {
              mempool.size(); // synchronized — cannot proceed under the hold
              syncReadDone.set(true);
            },
            "sync-reader");
    syncReader.start();

    // The lock-free serve read MUST return immediately even though the monitor is held.
    AtomicReference<List<TxProvider.Entry>> got = new AtomicReference<>();
    AtomicLong elapsedMs = new AtomicLong(-1);
    Thread serve =
        new Thread(
            () -> {
              long t0 = System.nanoTime();
              got.set(provider.entriesFrom(0, 10));
              elapsedMs.set((System.nanoTime() - t0) / 1_000_000L);
            },
            "serve-reader");
    serve.start();
    serve.join(2000);

    assertTrue(elapsedMs.get() >= 0, "entriesFrom returned (did not deadlock)");
    assertTrue(
        elapsedMs.get() < 1000,
        "entriesFrom returned lock-free (" + elapsedMs.get() + "ms) while the monitor was held");
    assertNotNull(got.get(), "serve got a result");
    assertEquals(1, got.get().size(), "the lock-free serve still sees the committed tx");

    // The synchronized reader is genuinely blocked (proving the monitor is really held), and only
    // completes once we release it — the contrast that makes the lock-free result meaningful.
    Thread.sleep(150);
    assertFalse(syncReadDone.get(), "a synchronized read is blocked by the held monitor");

    release.countDown();
    holder.join(2000);
    syncReader.join(2000);
    assertTrue(syncReadDone.get(), "the synchronized read completes once the monitor is released");
  }

  @Test
  @DisplayName("a concurrent serve loop is not gated behind a concurrent O(mempool) revalidate")
  void concurrentServeNeverBlocksBehindAConcurrentRevalidate() throws Exception {
    // A 2000-tx mempool — the observed flood depth (RCA §1.1/plan Part 3 ground-truth scenario).
    Mempool mempool = Mempool.witnessesValid(256 << 20);
    for (int i = 0; i < 2000; i++) {
      assertTrue(mempool.add(tx(i)), "seed tx " + i);
    }
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);

    AtomicBoolean run = new AtomicBoolean(true);
    AtomicLong revalidateCount = new AtomicLong();
    AtomicLong serveCount = new AtomicLong();
    AtomicReference<Throwable> err = new AtomicReference<>();
    CountDownLatch go = new CountDownLatch(1);
    // Serve rounds that completed while a revalidate was IN FLIGHT — the direct evidence that the
    // serve path is not gated behind the revalidate's monitor. See the assertion below.
    // The revalidate ROUND number, incremented as each one starts. A boolean is not enough: the
    // revalidator loops back-to-back, so a serve round that BLOCKED on the monitor could finish
    // inside the NEXT revalidate and still look concurrent. Same round in and out is the real test.
    AtomicLong revalidateRound = new AtomicLong();
    java.util.concurrent.atomic.AtomicBoolean inRevalidate =
        new java.util.concurrent.atomic.AtomicBoolean();
    AtomicLong servedDuringRevalidate = new AtomicLong();

    // Stand-in for the adopt-path cost (MempoolPruneBlockSink.endReorgBatch -> revalidate): an
    // O(mempool) synchronized rescan, run back-to-back on its own thread.
    Thread revalidator =
        new Thread(
            () -> {
              try {
                go.await();
                while (run.get()) {
                  revalidateRound.incrementAndGet();
                  inRevalidate.set(true);
                  try {
                    mempool.revalidate();
                  } finally {
                    inRevalidate.set(false);
                  }
                  revalidateCount.incrementAndGet();
                }
              } catch (Throwable t) {
                err.compareAndSet(null, t);
              }
            },
            "revalidate");

    // Stand-in for the N2N TxSubmission2 serve loop: entriesFrom on its own thread.
    Thread server =
        new Thread(
            () -> {
              try {
                go.await();
                while (run.get()) {
                  boolean during = inRevalidate.get();
                  long round = revalidateRound.get();
                  provider.entriesFrom(0, 50);
                  serveCount.incrementAndGet();
                  if (during && inRevalidate.get() && revalidateRound.get() == round) {
                    // Entered and left this serve round inside the SAME revalidate: impossible if
                    // the serve path had to take the monitor that revalidate is holding.
                    servedDuringRevalidate.incrementAndGet();
                  }
                }
              } catch (Throwable t) {
                err.compareAndSet(null, t);
              }
            },
            "serve");

    revalidator.start();
    server.start();
    go.countDown();
    Thread.sleep(500);
    run.set(false);
    revalidator.join(5_000);
    server.join(5_000);
    assertFalse(revalidator.isAlive(), "revalidate thread finished (no deadlock)");
    assertFalse(server.isAlive(), "serve thread finished (no deadlock)");

    assertNull(err.get(), () -> "concurrent access surfaced an error: " + err.get());
    assertTrue(revalidateCount.get() > 0, "the O(mempool) revalidate kept making progress");
    assertTrue(serveCount.get() > 0, "the serve loop kept making progress");
    // THE KEY ASSERTION: the lock-free serve path is NOT gated behind the revalidate holding the
    // monitor. This used to be expressed as a THROUGHPUT RATIO (serve > revalidate * 5), which is a
    // proxy for the property and depends on how the two threads happen to be scheduled: under a
    // fully parallel tree run it measured serve=296 revalidate=80 and failed, while passing every
    // time in isolation. A test that fails for reasons unrelated to what it tests is how a suite
    // gets its failures ignored.
    //
    // The property itself is load-independent: a serve round that both began and ended while a
    // revalidate was in flight cannot have taken the monitor that revalidate holds. Pre-fix (a
    // synchronized snapshot()) that count is necessarily ZERO, so this is strictly more
    // discriminating than the ratio it replaces, not weaker.
    assertTrue(
        servedDuringRevalidate.get() > 0,
        () ->
            "no serve round completed while a revalidate held the mempool monitor (serve="
                + serveCount.get()
                + " revalidate="
                + revalidateCount.get()
                + ") — the serve path is gated behind the O(mempool) revalidate");
  }

  @Test
  @DisplayName("relaxedLocalOnly gate still withholds a relayed tx under the lock-free serve path")
  void relaxedLocalOnlyGateStillAppliesUnderTheLockFreePath() {
    Mempool mempool = Mempool.witnessesValid(1 << 20); // relaxed => requireFullValidation gate ON
    byte[] localCbor = standaloneTx(filled(32, 0x01));
    byte[] relayedCbor = standaloneTx(filled(32, 0x02));
    Mempool.Result localResult = mempool.admit(localCbor, true);
    Mempool.Result relayedResult = mempool.admit(relayedCbor, false);
    assertTrue(localResult instanceof Mempool.Accepted, "local-origin tx admitted: " + localResult);
    assertTrue(relayedResult instanceof Mempool.Accepted, "relayed tx admitted: " + relayedResult);
    assertEquals(2, mempool.size(), "both txs held");

    // The default (production) provider requires full validation to diffuse a relayed tx; a
    // relaxed mempool never has it, so relaxedLocalOnly is active — the anti-spam gate under test.
    MempoolTxProvider provider = new MempoolTxProvider(mempool);
    List<TxProvider.Entry> served = provider.entriesFrom(0, 10);

    assertEquals(1, served.size(), "only the local-origin tx diffuses from a relaxed mempool");
    byte[] localTxId = Mempool.Tx.decode(localCbor).transaction().txId();
    assertEquals(
        java.util.HexFormat.of().formatHex(localTxId),
        java.util.HexFormat.of().formatHex(served.get(0).txId()),
        "the served entry is the local-origin tx, not the withheld relayed one");
  }

  @Test
  @DisplayName("a duplicate local submission immediately republishes relaxed diffusion eligibility")
  void localResubmissionImmediatelyUpgradesTheLockFreeOriginSnapshot() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] cbor = standaloneTx(filled(32, 0x03));
    MempoolTxProvider provider = new MempoolTxProvider(mempool);

    assertTrue(mempool.admit(cbor, false) instanceof Mempool.Accepted);
    assertTrue(provider.entriesFrom(0, 10).isEmpty(), "a relayed relaxed tx stays withheld");

    assertTrue(mempool.admit(cbor, true) instanceof Mempool.Accepted);
    List<TxProvider.Entry> served = provider.entriesFrom(0, 10);

    assertEquals(1, mempool.size(), "the origin upgrade is idempotent, not a duplicate insert");
    assertEquals(1, served.size(), "the local upgrade is visible without another held-set change");
    assertEquals(
        java.util.HexFormat.of().formatHex(Mempool.Tx.decode(cbor).transaction().txId()),
        java.util.HexFormat.of().formatHex(served.get(0).txId()));
  }
}
