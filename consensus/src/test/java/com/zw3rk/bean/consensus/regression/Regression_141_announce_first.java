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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.AsyncForgeTelemetry;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for P0.3 / task #141 — <b>announce-first</b>: the forge critical path must carry only
 * the ChainDB append + {@code notifyAll}; the block-body snapshot and the per-forge telemetry move
 * off the block-producer thread. See lode/plan/forge-adoption-diffusion-improvement-plan.md §P0.3.
 *
 * <p>Three guarantees are pinned here (the node-app companion {@code
 * Regression_141_forge_service_defers_body} pins the end-to-end lazy-body behaviour through {@code
 * ForgeService}):
 *
 * <ol>
 *   <li><b>Byte-exact output</b> — a leader slot forged through the new lazy {@code Supplier} body
 *       overload produces bytes identical to the eager {@code List} overload. The refactor changes
 *       <em>when</em> the body snapshot is taken, never <em>what</em> is forged.
 *   <li><b>Lazy body</b> — {@link ForgeLoop#forgeSlot(long, byte[], Ratio, Ratio,
 *       java.util.function.Supplier)} does not evaluate the body supplier on a non-leader slot: the
 *       block body is built only once leadership is confirmed.
 *   <li><b>FIFO drain</b> — {@link AsyncForgeTelemetry} runs submitted tasks strictly in submission
 *       order (so the CSV rows for block N land before block N+1's), and its bound drops rather
 *       than blocking the producer when the queue is full.
 * </ol>
 */
final class Regression_141_announce_first {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /**
   * A fresh loop over an empty ChainDB at {@code dir}, with deterministic pool keys (Conway 10).
   */
  private static ForgeLoop freshLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
  }

  private static List<RawTx> twoTxs() {
    byte[] b0 = new CborWriter().writeUInt(111).toByteArray();
    byte[] w0 = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] b1 = new CborWriter().writeUInt(222).toByteArray();
    byte[] w1 = new CborWriter().writeMapHeader(0).toByteArray();
    return List.of(new RawTx(b0, w0, null, true), new RawTx(b1, w1, null, true));
  }

  /**
   * (1) A leader slot forged through the lazy {@code Supplier} overload is byte-for-byte identical
   * to the eager {@code List} overload — same block, header, hash, body size and tx count.
   * Announce- first must not perturb the forged bytes.
   */
  @Test
  void lazySupplierBodyForgesByteIdenticalBytesToTheEagerList(@TempDir Path dir)
      throws IOException {
    byte[] nonce = bytes(4, 32);
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ always leads
    List<RawTx> txs = twoTxs();

    // Two independent fresh loops (identical keys + seed) forge the SAME slot as block 0: one with
    // the eager list, one with a lazy supplier of the same list.
    ForgeLoop eager = freshLoop(dir.resolve("eager"));
    ForgeLoop lazy = freshLoop(dir.resolve("lazy"));

    ForgeLoop.Forged a = eager.forgeSlot(100, nonce, one, one, txs).orElseThrow();
    ForgeLoop.Forged b = lazy.forgeSlot(100, nonce, one, one, () -> txs).orElseThrow();

    assertArrayEquals(a.block(), b.block(), "forged block bytes must be identical");
    assertArrayEquals(a.header(), b.header(), "forged header bytes must be identical");
    assertArrayEquals(a.hash(), b.hash(), "block hash must be identical");
    assertEquals(a.bodySize(), b.bodySize(), "body size must be identical");
    assertEquals(a.txCount(), b.txCount(), "tx count must be identical");
    assertEquals(2, b.txCount(), "the lazy path still carries the supplied transactions");
  }

  /**
   * (2) On a non-leader slot the body supplier is never evaluated — forgeSlot returns at the
   * leadership check, before the body is built, so no block-body construction (nor any snapshot
   * side effect the supplier carries) happens on a slot the pool does not lead.
   */
  @Test
  void bodySupplierIsNotEvaluatedOnANonLeaderSlot(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    AtomicInteger evaluations = new AtomicInteger();
    // Zero relative stake never leads (p = 1 - (1-f)^0 = 0, even at f = 1).
    boolean forged =
        loop.forgeSlot(
                100,
                bytes(4, 32),
                Ratio.ZERO,
                Ratio.of(1, 1),
                () -> {
                  evaluations.incrementAndGet();
                  return List.<RawTx>of();
                })
            .isPresent();
    assertFalse(forged, "a zero-stake pool does not forge");
    assertEquals(0, evaluations.get(), "the body supplier must NOT run on a non-leader slot");
    assertTrue(loop.chainDb().tip().isEmpty(), "the chain stays empty");
  }

  /**
   * (2b) On a leader slot the body supplier IS evaluated (exactly once) — the deferral must not
   * drop the body when the pool does lead.
   */
  @Test
  void bodySupplierRunsExactlyOnceOnALeaderSlot(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir);
    AtomicInteger evaluations = new AtomicInteger();
    Ratio one = Ratio.of(1, 1);
    boolean forged =
        loop.forgeSlot(
                100,
                bytes(4, 32),
                one,
                one,
                () -> {
                  evaluations.incrementAndGet();
                  return twoTxs();
                })
            .isPresent();
    assertTrue(forged, "an always-leading pool forges");
    assertEquals(1, evaluations.get(), "the body supplier runs exactly once, after leadership");
  }

  /**
   * (3) The async drain runs tasks strictly in submission (FIFO) order and drops none when the
   * queue is not overrun — the CSV-append-order guarantee the announce-first CSV routing depends
   * on.
   */
  @Test
  void asyncDrainPreservesSubmissionOrder() {
    int n = 500;
    List<Integer> observed = Collections.synchronizedList(new ArrayList<>());
    try (AsyncForgeTelemetry drain = new AsyncForgeTelemetry(1024)) {
      for (int i = 0; i < n; i++) {
        int idx = i;
        drain.submit(() -> observed.add(idx));
      }
    } // close() flushes: drain what remains, then join.
    List<Integer> expected = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      expected.add(i);
    }
    assertEquals(expected, observed, "the single-consumer drain must run tasks in FIFO order");
  }

  /**
   * (3b) The drain is bounded and non-blocking: when the consumer is stalled and the queue is
   * overrun, excess tasks are DROPPED (counted) rather than blocking the producer thread. The
   * announce path must never park on a full telemetry queue.
   */
  @Test
  void asyncDrainDropsRatherThanBlocksWhenFull() throws InterruptedException {
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger ran = new AtomicInteger();
    try (AsyncForgeTelemetry drain = new AsyncForgeTelemetry(2)) {
      // First task blocks the single consumer, so the bounded (cap 2) queue backs up.
      drain.submit(
          () -> {
            try {
              release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
            ran.incrementAndGet();
          });
      // Submit far more than the queue can hold while the consumer is parked on the first task.
      for (int i = 0; i < 100; i++) {
        drain.submit(ran::incrementAndGet);
      }
      assertTrue(drain.dropped() > 0, "a full bounded queue must drop, not block the producer");
      release.countDown();
    } // close() flushes the survivors.
    assertTrue(ran.get() >= 1, "the blocking task itself still ran");
  }
}
