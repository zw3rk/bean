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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.node.forge.ForgeReconcileWait;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E27 driven through {@link ForgeLoop#forgeSlot} (real threads, short real waits), not only through
 * the gate: the body is drawn after the gate, so the invariant that matters is what the mempool
 * looked like AT THE MOMENT the body was drawn, relative to the tip the block is built on.
 */
final class ForgeReconcileWaitForgeLoopTest {

  private static final long KES_PERIOD = 129_600;
  private static final Ratio ONE = Ratio.of(1, 1); // every slot leads
  private static final byte[] NONCE = bytes(4, 32);

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A pool over the shared chain store; {@code salt} makes its keys distinct. */
  private static ForgeLoop pool(ChainDb db, int salt) throws Exception {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1 + salt, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2 + salt, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3 + salt, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    return new ForgeLoop(db, vrf, coldVkey, opcert, kes, KES_PERIOD, 10, 0);
  }

  private static Mempool armed() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(filled(1), 0), UtxoEntry.ofCoin(10_000_000L));
    return new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  private static void publish(Mempool m, long slot, byte[] hash) {
    m.publishRevalidatedAt(new LedgerPoint(slot, hash));
  }

  private static void addBlock(ChainDb db, long blockNo, long slot, byte[] hash, byte[] prev) {
    assertTrue(
        db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {1}, new byte[] {2})));
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** The production wiring of the gate + wait, for a slot that started at {@code slotStartNanos}. */
  private static ForgeLoop.ForgeableGate gate(
      ChainDb db,
      Mempool mempool,
      long waitMs,
      long slotLenMs,
      long buildNanos,
      long slotStartNanos,
      ForgeReconcileWait.Stats stats) {
    ForgeReconcileWait.Config cfg =
        new ForgeReconcileWait.Config(
            ProducerWiring.mempoolReadiness(mempool),
            waitMs,
            s -> System.nanoTime() - slotStartNanos,
            s -> slotLenMs * 1_000_000L - (System.nanoTime() - slotStartNanos),
            () -> buildNanos,
            System::nanoTime,
            db::tip,
            stats);
    return ProducerWiring.composeMempoolReadiness(null, mempool, false, cfg);
  }

  /** A body supplier that records the mempool's reconciled point at the moment it is drawn. */
  private static Supplier<List<RawTx>> body(
      Mempool mempool, AtomicReference<LedgerPoint> reconciledWhenDrawn, AtomicInteger draws) {
    return () -> {
      draws.incrementAndGet();
      reconciledWhenDrawn.set(mempool.revalidatedAt());
      return List.of();
    };
  }

  @Test
  void aTipThatMovesDuringTheWaitIsFollowedAndNoBodyIsDrawnFromPreTipState(@TempDir Path dir)
      throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop = pool(db, 0);
    ForgeLoop.Forged t1 = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    Mempool mempool = armed();
    publish(mempool, t1.slot(), t1.hash());
    byte[] t2 = filled(0xB2);
    byte[] t3 = filled(0xB3);
    addBlock(db, t1.blockNo() + 1, 110, t2, t1.hash()); // adopted just before the slot
    mempool.publishReorgInFlight(true); // its bracket is open: the reconcile is coming
    mempool.publishRevalidatedAt(null);

    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();
    loop.setForgeableGate(gate(db, mempool, 3_000, 10_000, 0L, System.nanoTime(), stats));
    Thread mover =
        Thread.ofPlatform()
            .start(
                () -> {
                  sleep(100);
                  addBlock(db, t1.blockNo() + 2, 112, t3, t2); // the tip moves under the wait
                  sleep(100);
                  publish(mempool, 110, t2); // the reconcile of the OLD tip lands: now stale
                  sleep(100);
                  publish(mempool, 112, t3); // the reconcile of the new tip
                  mempool.publishReorgInFlight(false);
                });
    AtomicReference<LedgerPoint> drawnAt = new AtomicReference<>();
    AtomicInteger draws = new AtomicInteger();

    ForgeLoop.Forged forged =
        loop.forgeSlot(113, NONCE, ONE, ONE, body(mempool, drawnAt, draws)).orElseThrow();
    mover.join(10_000);

    assertArrayEquals(t3, forged.prevHash(), "built on the tip as it is NOW, not the stale one");
    assertEquals(1, draws.get(), "one body drawn");
    assertEquals(
        new LedgerPoint(112, t3),
        drawnAt.get(),
        "the body was drawn only once the mempool was reconciled at the tip being extended");
    assertEquals(1, stats.passed());
  }

  @Test
  void twoLedPoolsInOneSlotShareTheOneBudgetAndCountOnce(@TempDir Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop poolA = pool(db, 0);
    ForgeLoop poolB = pool(db, 10);
    ForgeLoop.Forged t1 = poolA.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    Mempool mempool = armed();
    publish(mempool, t1.slot(), t1.hash());
    addBlock(db, t1.blockNo() + 1, 110, filled(0xB2), t1.hash());
    mempool.publishReorgInFlight(true); // a bracket that never closes within the budget
    mempool.publishRevalidatedAt(null);

    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();
    ForgeLoop.ForgeableGate shared = gate(db, mempool, 400, 10_000, 0L, System.nanoTime(), stats);
    poolA.setForgeableGate(shared);
    poolB.setForgeableGate(shared);
    AtomicInteger draws = new AtomicInteger();
    AtomicReference<LedgerPoint> drawnAt = new AtomicReference<>();

    long t0 = System.nanoTime();
    assertTrue(poolA.forgeSlot(113, NONCE, ONE, ONE, body(mempool, drawnAt, draws)).isEmpty());
    long afterA = System.nanoTime();
    assertTrue(poolB.forgeSlot(113, NONCE, ONE, ONE, body(mempool, drawnAt, draws)).isEmpty());
    long afterB = System.nanoTime();

    assertTrue((afterA - t0) / 1_000_000L >= 350, "pool A used the budget");
    assertTrue((afterB - afterA) / 1_000_000L < 150, "pool B did not wait a second budget");
    assertEquals(0, draws.get(), "no body was ever drawn from unreconciled state");
    assertEquals(1, stats.timeout(), "one outcome for the slot, not one per pool");
    assertEquals(0, stats.notApplicable());
  }

  @Test
  void theBuildReserveEndsTheWaitBeforeTheSlotDoesAndALateReconcileIsNotAwaited(@TempDir Path dir)
      throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop = pool(db, 0);
    ForgeLoop.Forged t1 = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    Mempool mempool = armed();
    publish(mempool, t1.slot(), t1.hash());
    byte[] t2 = filled(0xB2);
    addBlock(db, t1.blockNo() + 1, 110, t2, t1.hash());
    mempool.publishReorgInFlight(true);
    mempool.publishRevalidatedAt(null);

    // 800 ms slot, 300 ms last build: the wait may use at most 500 ms of the 2 s configured.
    ForgeReconcileWait.Stats stats = new ForgeReconcileWait.Stats();
    loop.setForgeableGate(gate(db, mempool, 2_000, 800, 300_000_000L, System.nanoTime(), stats));
    Thread late =
        Thread.ofPlatform()
            .start(
                () -> {
                  sleep(650);
                  publish(mempool, 110, t2);
                });
    AtomicInteger draws = new AtomicInteger();
    long t0 = System.nanoTime();

    boolean forged =
        loop.forgeSlot(113, NONCE, ONE, ONE, body(mempool, new AtomicReference<>(), draws))
            .isPresent();
    long waitedMs = (System.nanoTime() - t0) / 1_000_000L;
    late.join(10_000);

    assertFalse(forged, "the reconcile at 650 ms is past the 500 ms the reserve leaves");
    assertTrue(
        waitedMs >= 450 && waitedMs < 640, "waited ~500 ms, not the configured 2 s: " + waitedMs);
    assertEquals(0, draws.get());
    assertEquals(1, stats.timeout());
  }
}
