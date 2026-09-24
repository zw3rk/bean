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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the <b>consensus carrier-isolation</b> guarantee (#20): the CPU/carrier layer of
 * the tx-flood wedge. #21 (mux priority) makes ChainSync/BlockFetch bytes arrive first and #23 (the
 * liveness watchdog) sheds best-effort tx-serving once a stall is detected — but neither guarantees
 * that the loop which ADOPTS and VALIDATES the freshest chain gets CPU time to PROCESS those bytes.
 * bean runs its hundreds of mini-protocols on virtual threads sharing ONE carrier pool; a diffusion
 * flood that saturates every carrier can leave a consensus loop scheduled as a virtual thread with
 * no carrier, so the adopted tip freezes even though the data is in hand.
 *
 * <p>The fix ({@link ConsensusScheduler}): run the continuous chain-selection / adoption ticker on
 * a DEDICATED PLATFORM thread — OS-scheduled, structurally immune to virtual-thread carrier
 * starvation — exactly as the block-producer loop already runs (the #65/#104 precedent). These
 * tests prove (1) the mechanism: a loop on a {@link ConsensusScheduler} platform carrier keeps
 * making progress while every virtual-thread carrier is pinned by a simulated flood, where a
 * virtual-thread loop starves; and (2) the wiring: {@link MultiPeerFollower}'s selection ticker is
 * actually such a platform thread.
 */
final class Regression_20_consensus_carrier_isolation {

  /**
   * THE CRUX (red on the pre-#20 shape, green now): saturate every virtual-thread carrier with
   * compute-bound busy virtual threads (a pure spin never blocks, so it PINS its carrier — mirrors
   * a tx flood monopolising the pool). A consensus loop on a {@link ConsensusScheduler} platform
   * carrier MUST keep advancing throughout; a control loop on a virtual thread — the pre-#20 shape
   * — is starved and barely advances. Also asserts graceful shutdown (the loop joins promptly once
   * its {@code running} flag flips) and no deadlock.
   */
  @Test
  @Timeout(60)
  void consensusLoopKeepsRunningWhileVirtualCarriersAreFloodPinned() throws Exception {
    int carriers = Runtime.getRuntime().availableProcessors();
    // Spawn well more pinners than carriers ⇒ every carrier is occupied by a never-yielding spin
    // and
    // a deep queue of ready pinners guarantees a freshly-started virtual thread cannot get a
    // carrier
    // for the whole hog window. Only `carriers` of them ever MOUNT (the never-unmounting spin holds
    // its carrier), so the mount latch is sized to `carriers`: once that many have started their
    // body every carrier is pinned. The queued pinners' countDowns are harmless no-ops on the
    // already-zero latch.
    int pinners = carriers * 2 + 2;
    AtomicBoolean hog = new AtomicBoolean(true);
    CountDownLatch carriersPinned = new CountDownLatch(carriers);
    List<Thread> hogs = new ArrayList<>();
    for (int i = 0; i < pinners; i++) {
      hogs.add(
          Thread.ofVirtual()
              .start(
                  () -> {
                    carriersPinned.countDown();
                    // A pure volatile-read spin: never a blocking point, so the virtual thread
                    // never
                    // unmounts — it pins its carrier and burns CPU, exactly like flood work would.
                    while (hog.get()) {
                      Thread.onSpinWait();
                    }
                  }));
    }
    assertTrue(
        carriersPinned.await(10, TimeUnit.SECONDS),
        "every virtual-thread carrier is pinned by a busy spinner");
    Thread.sleep(200); // let the pinners settle onto every carrier

    // CONTROL — the pre-#20 shape: the same loop on a VIRTUAL thread. Under saturation it cannot
    // get
    // a carrier, so it should make little-to-no progress.
    AtomicLong virtualProgress = new AtomicLong();
    AtomicBoolean virtualRun = new AtomicBoolean(true);
    Thread virtualLoop =
        Thread.ofVirtual()
            .start(
                () -> {
                  while (virtualRun.get()) {
                    virtualProgress.incrementAndGet();
                    Thread.onSpinWait();
                  }
                });

    // THE FIX — the consensus loop on a dedicated PLATFORM carrier via the seam under test.
    AtomicLong consensusProgress = new AtomicLong();
    AtomicBoolean consensusRun = new AtomicBoolean(true);
    Thread consensusLoop =
        ConsensusScheduler.startDedicatedLoop(
            "test-consensus-loop",
            () -> {
              while (consensusRun.get()) {
                consensusProgress.incrementAndGet();
                Thread.onSpinWait();
              }
            });
    assertFalse(
        consensusLoop.isVirtual(),
        "the consensus loop runs on a PLATFORM thread, not a virtual one");

    // Let both loops try to run under the flood for a fixed window.
    Thread.sleep(1_000);
    long consensusUnderLoad = consensusProgress.get();
    long virtualUnderLoad = virtualProgress.get();

    // THE GUARANTEE: the platform-thread consensus loop got carrier time and advanced hard. A
    // trivial increment loop on an OS-scheduled thread does far more than this even sharing cores
    // with the pinners — a deliberately conservative floor so the test is robust on small CI hosts.
    assertTrue(
        consensusUnderLoad > 100_000,
        "the platform consensus loop kept progressing under carrier saturation (was "
            + consensusUnderLoad
            + ")");
    // THE CONTRAST (starvation of the pre-#20 shape): the virtual loop lagged the platform loop by
    // a
    // wide margin because every carrier was pinned. Generous factor ⇒ robust across CI core counts.
    assertTrue(
        consensusUnderLoad > virtualUnderLoad * 20 + 1_000,
        "the platform loop vastly out-progressed the starved virtual loop (platform="
            + consensusUnderLoad
            + ", virtual="
            + virtualUnderLoad
            + ")");

    // GRACEFUL SHUTDOWN + NO DEADLOCK: flip the flags and everything joins promptly.
    consensusRun.set(false);
    consensusLoop.join(5_000);
    assertFalse(consensusLoop.isAlive(), "the consensus loop shut down gracefully");
    virtualRun.set(false);
    hog.set(false);
    virtualLoop.join(5_000);
    for (Thread t : hogs) {
      t.join(5_000);
    }
  }

  /**
   * WIRING: {@link MultiPeerFollower}'s continuous selection ticker — the driver of block adoption
   * + ledger validation — is started on a dedicated PLATFORM thread, so the carrier-isolation
   * guarantee above applies to the real adoption path, not just the seam in isolation.
   */
  @Test
  @Timeout(30)
  void selectionTickerRunsOnAPlatformThread(@TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    MultiPeerFollower follower = follower(db);
    // running == () -> false ⇒ the loop body's while-condition is false on entry, so the ticker
    // starts, runs zero selection ticks, and exits immediately. isVirtual() is a permanent property
    // of the Thread, so we can assert it regardless of the loop having already finished.
    Thread ticker = follower.startSelectionTicker(() -> false);
    assertFalse(ticker.isVirtual(), "the chain-select adoption ticker is a platform thread (#20)");
    ticker.join(5_000);
    assertFalse(ticker.isAlive(), "the ticker exits cleanly when running is false");
    db.close();
  }

  // ── minimal follower harness (mirrors Regression_23_liveness_watchdog) ───────────────────────

  private MultiPeerFollower follower(ChainDb db) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        address -> {
          throw new UnsupportedOperationException("follow() is not exercised by this test");
        },
        Point.ORIGIN,
        0L,
        MultiPeerConfig.builder().build());
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Supplier<PeerHeaderValidator> validatorFactory() {
    return () ->
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> true,
            2160);
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
