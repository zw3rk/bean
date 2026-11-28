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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.node.LocliForgeCapture;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code LedgerMetrics} trace: upstream's fragment density over the bean chain, and one
 * emitted line sampling the live ledger and chain. Density cases mirror the reference stdout
 * (slot 99 → 18/99, slot 199 → 1/6).
 */
final class LedgerMetricsSamplerTest {

  private static ImmutableDb.StoredBlock block(long blockNo, long slot) {
    return new ImmutableDb.StoredBlock(
        blockNo, slot, new byte[] {(byte) blockNo}, new byte[0], new byte[0]);
  }

  @Test
  void emptyChainReadsZero() {
    assertEquals(0.0, LedgerMetricsSampler.chainDensity(Optional.empty(), Optional.empty(), 0L));
  }

  @Test
  void singleBlockChainReadsZero() {
    // The oldest block never contributes — exactly like upstream's one-block chain.
    assertEquals(
        0.0,
        LedgerMetricsSampler.chainDensity(
            Optional.of(block(0, 5)), Optional.of(block(0, 5)), 0L));
  }

  @Test
  void densityMatchesTheReferenceNode() {
    // Reference slot 99: 0.181818… = 18/99 (19 forged blocks, bean numbers 0..18).
    assertEquals(
        18.0 / 99.0,
        LedgerMetricsSampler.chainDensity(
            Optional.of(block(18, 99)), Optional.of(block(0, 5)), 0L));
    // Reference slot 199: 0.1666… = 1/6.
    assertEquals(
        1.0 / 6.0,
        LedgerMetricsSampler.chainDensity(
            Optional.of(block(1, 6)), Optional.of(block(0, 0)), 0L),
        1e-12);
  }

  @Test
  void zeroSlotSpanReadsZero() {
    assertEquals(
        0.0,
        LedgerMetricsSampler.chainDensity(
            Optional.of(block(3, 100)), Optional.of(block(0, 100)), 100L));
  }

  @Test
  void anchoredChainSpansFromTheAnchor() {
    // A chain retained from block 1000 under anchor slot 1000: only the post-anchor span counts.
    assertEquals(
        18.0 / 99.0,
        LedgerMetricsSampler.chainDensity(
            Optional.of(block(1018, 1099)), Optional.of(block(1000, 1001)), 1000L));
  }

  @Test
  void emitReportsTheExactTipUtxoCount(@TempDir Path dir) throws Exception {
    // F2: validationBaseSize is the maintained exact tip count, so with an emitter installed
    // the sampler emits the line with the exact values (one live output, one delegation).
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    addBlock(chainDb, 0, 5, new byte[32]);
    addBlock(chainDb, 1, 9, new byte[] {1});
    Mempool mempool =
        new Mempool(
            new HashMap<>(
                Map.of(
                    new Transaction.Input(new byte[32], 0),
                    new UtxoEntry(1_000_000L, null, MultiAsset.EMPTY, 0))),
            null,
            -1,
            1 << 20);
    LedgerState ledger = new LedgerState();
    ledger.seedDelegations(Map.of(Credential.keyHash(new byte[28]), new byte[28]));
    LedgerStateTracker tracker = new LedgerStateTracker(ledger);
    SlotClock clock = new SlotClock(Instant.EPOCH, Duration.ofSeconds(1));

    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      LedgerMetricsSampler.emit(clock, chainDb, mempool, tracker, 9L);
      String text = capture.text();
      assertTrue(text.contains("\"ns\":\"LedgerMetrics\""), text);
      assertTrue(text.contains("\"slot\":9"), text);
      // utxoSize is the last data key, so the closing brace pins the exact value.
      assertTrue(text.contains("\"utxoSize\":1}"), text);
      assertTrue(text.contains("\"delegMapSize\":1"), text);
      // Two blocks (0..1) over slots 5..9: (1-0)/(9-0) = 1/9.
      assertTrue(text.contains("\"chainDensity\":" + (1.0 / 9.0)), text);
      assertTrue(text.contains("\"sev\":\"Info\""), text);
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void emitSkipsTheLineWhenTheMempoolIsRelaxed(@TempDir Path dir) throws Exception {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    Mempool relaxed = Mempool.witnessesValid(1 << 20);
    LedgerStateTracker tracker = new LedgerStateTracker(new LedgerState());
    SlotClock clock = new SlotClock(Instant.EPOCH, Duration.ofSeconds(1));

    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      LedgerMetricsSampler.emit(clock, chainDb, relaxed, tracker, 9L);
      assertFalse(capture.text().contains("LedgerMetrics"), "relaxed: no UTxO, no line");
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void emitWithTraceOffTakesNoLiveStateLocks(@TempDir Path dir) throws Exception {
    // No emitter installed: the hookup must drop the sample supplier before it runs, so none of
    // validationBaseSize / firstBlock / delegationCount may execute. A second thread holds all
    // three monitors; emit runs on a third thread and must complete while they are held — a
    // lock-taking emit would block past the join and fail. The join bounds the failure; the
    // pass path completes in milliseconds with no timing assumption.
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    Mempool mempool = new Mempool(new HashMap<>(Map.of()), null, -1, 1 << 20);
    LedgerStateTracker tracker = new LedgerStateTracker(new LedgerState());
    SlotClock clock = new SlotClock(Instant.EPOCH, Duration.ofSeconds(1));

    CountDownLatch holding = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Thread holder =
        Thread.ofVirtual()
            .start(
                () -> {
                  synchronized (mempool) {
                    synchronized (chainDb) {
                      synchronized (tracker) {
                        holding.countDown();
                        try {
                          release.await(60, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                      }
                    }
                  }
                });
    assertTrue(holding.await(60, TimeUnit.SECONDS), "holder thread took the locks");
    try {
      Thread emitter =
          Thread.ofVirtual()
              .start(() -> LedgerMetricsSampler.emit(clock, chainDb, mempool, tracker, 9L));
      emitter.join(10_000);
      assertFalse(emitter.isAlive(), "emit blocked on a live-state lock with the trace off");
    } finally {
      release.countDown();
      holder.join(60_000);
    }
  }

  private static void addBlock(ChainDb chainDb, long blockNo, long slot, byte[] hash) {
    byte[] prev = chainDb.tip().map(ImmutableDb.StoredBlock::hash).orElse(new byte[0]);
    assertTrue(
        chainDb.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, new byte[] {1},
            new byte[] {2})));
  }
}
