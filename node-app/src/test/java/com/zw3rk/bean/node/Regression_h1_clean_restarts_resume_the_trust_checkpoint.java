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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.storage.SealPolicy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * H1 (owner decision 2026-11-22: "align writes now"): N clean restarts of a pruned, checkpointing
 * node must all TRUST-resume. Live on preview a clean SIGTERM left the UTxO overlay frontier one
 * block past the settled ledger checkpoint ("#157 checkpoint at slot 128643815 NOT honoured (UTxO
 * overlay frontier 128643825 != checkpoint settled slot 128643815)"), because the shutdown
 * persisted the overlay at the durable tip while the η checkpoint, rewritten every 15 s by its own
 * thread, still named an older block, so the gated ledger write was skipped. On a pruned store the
 * next boot then has to stop (RT3).
 *
 * <p>The production pieces run here as the node runs them: the chain store (one 10-slot segment per
 * block, k=1), the off-heap UTxO overlay with its point file, the settled nonce and ledger
 * checkpointers, the pruner floors, the shutdown order of {@link ShutdownCheckpointAlignment}, and
 * on each restart {@code LedgerCheckpointResume.validate} plus the boot's gap guard.
 */
final class Regression_h1_clean_restarts_resume_the_trust_checkpoint {

  private static final int RESTARTS = 8;
  private static final int BLOCKS_PER_RUN = 9;
  private static final long WINDOW_SLOTS = 30;
  private static final byte[] BASE_HASH = filled(32, 0xB0);
  private static final LedgerPoint BASE = new LedgerPoint(1, BASE_HASH);
  private static final EpochSchedule EPOCHS = new EpochSchedule(10, 0, 0, 10);

  /** A node's durable state directories; one instance per restart opens them again. */
  private record Dirs(Path root) {
    Path chain() {
      return root.resolve("immutable");
    }

    Path base() {
      return root.resolve("base");
    }

    Path overlay() {
      return root.resolve("overlay");
    }

    Path pointFile() {
      return root.resolve("utxo-overlay-lsm-point");
    }

    Path eta() {
      return PraosNonceCheckpoint.defaultPath(root);
    }
  }

  /** One boot of the node over {@code dirs}. */
  private static final class Boot implements AutoCloseable {
    final ChainDb db;
    final RawUtxoStore raw;
    final LsmUtxoStore lsm;
    final SnapshotUtxoLsm overlay;
    final SettledNonceCheckpointer nonce;
    final SettledLedgerCheckpointer ledger;

    Boot(Dirs dirs, boolean first) throws Exception {
      db = new ChainDb(new ImmutableDb(dirs.chain(), new SealPolicy(Long.MAX_VALUE, 10, 0)), 1);
      raw =
          first
              ? RawUtxoStore.build(dirs.base(), List.<RawUtxoStore.Entry>of().iterator())
              : RawUtxoStore.open(dirs.base());
      lsm =
          first
              ? LsmUtxoStore.create(dirs.overlay(), BloomFilter.DEFAULT_BITS_PER_KEY)
              : LsmUtxoStore.open(dirs.overlay(), BloomFilter.DEFAULT_BITS_PER_KEY);
      overlay = new SnapshotUtxoLsm(null, 0, raw, lsm, BASE, 1_000, 1_000, dirs.pointFile());
      Optional<PraosNonceCheckpoint> eta = PraosNonceCheckpoint.readFrom(dirs.eta());
      nonce =
          eta.isPresent()
              ? new SettledNonceCheckpointer(
                  eta.get().nonces(),
                  eta.get().epoch(),
                  new HashMap<>(eta.get().opcertCounters()),
                  eta.get().hash(),
                  db.get(eta.get().hash()).orElseThrow().blockNo(),
                  EPOCHS,
                  2L,
                  dirs.eta())
              : new SettledNonceCheckpointer(
                  seedNonces(),
                  0L,
                  new HashMap<>(),
                  BASE_HASH,
                  Long.MIN_VALUE,
                  EPOCHS,
                  2L,
                  dirs.eta());
      LedgerPoint ledgerSeed = first ? BASE : overlay.currentPoint();
      ledger = new SettledLedgerCheckpointer(tracker(), gov(), dirs.root(), ledgerSeed);
      ledger.setPulserSidecar(point -> Optional.of(new byte[] {1})); // past an epoch boundary
    }

    /** The resume check a TRUST boot makes; empty is a refusal. */
    Optional<LedgerCheckpointResume.Validated> resume(Dirs dirs) {
      return LedgerCheckpointResume.validate(
          LedgerCheckpointStore.load(dirs.root()),
          db,
          overlay.currentPoint(),
          PraosNonceCheckpoint.readForResume(dirs.eta()));
    }

    /** Store and settle one block that the overlay has not applied yet (the store leads). */
    void storeOnly(long blockNo, long slot, byte[] prev) {
      byte[] header = header(blockNo, slot, prev);
      byte[] hash = BlockHeader.decode(header).headerHash();
      assertTrue(
          db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, header, block(header, slot))));
      db.awaitSettled();
    }

    /** Follow one block: store it, settle it, fold it into the overlay. */
    void follow(long blockNo, long slot, byte[] prev) {
      byte[] header = header(blockNo, slot, prev);
      byte[] hash = BlockHeader.decode(header).headerHash();
      byte[] body = block(header, slot);
      assertTrue(db.addBlock(new ChainDb.Block(blockNo, slot, hash, prev, header, body)));
      db.awaitSettled();
      overlay.applyBlock(new LedgerPoint(slot, hash), body);
    }

    /** The node's periodic overlay + ledger tick (BootServices), bounded to the durable tip. */
    void periodicTick() {
      overlay.persistUpTo(db.immutable().tipSlot().orElse(Long.MIN_VALUE));
      ledger.advanceTo(db, ShutdownCheckpointAlignment.overlayFrontierBlockNo(overlay, db));
    }

    /** The pruner with the production floors (Pruner.tick takes the min). */
    void prune() {
      long settled = db.settledTip().map(StoredBlock::slotNo).orElse(0L);
      long horizon = Math.max(0, settled - WINDOW_SLOTS);
      long floor =
          Math.min(
              LocalServicesStage.pruneCheckpointFloor(overlay),
              LocalServicesStage.restartFoldFloor(true, BASE, true, ledger.resumableSlot()));
      db.pruneBelow(Math.min(horizon, floor));
    }

    /** The production shutdown order (ServeStage's hook steps, through the bounded runner). */
    void shutdown() {
      AtomicReference<ShutdownCheckpointAlignment.SealOutcome> outcome = new AtomicReference<>();
      AtomicReference<LongFunction<Optional<StoredBlock>>> sealRef =
          new AtomicReference<>(ceiling -> nonce.sealAtSettledTip(db, ceiling));
      AtomicReference<MultiForkUtxoSink> sinkRef = new AtomicReference<>(null);
      int failed =
          FullNodeMain.runBoundedShutdownSteps(
              ServeStage.shutdownAlignmentSteps(
                  sealRef, sinkRef, overlay, new AtomicReference<>(ledger), db, outcome),
              Duration.ofSeconds(30));
      assertEquals(0, failed, "the production shutdown order seals and aligns cleanly here");
    }

    /** The shutdown order before the fix: overlay at the durable tip, then the gated ledger. */
    void unalignedShutdown() {
      overlay.persistUpTo(db.immutable().tipSlot().orElse(Long.MIN_VALUE));
      ledger.advanceAtShutdown(db);
    }

    @Override
    public void close() {
      db.close();
      lsm.close();
      raw.close();
    }
  }

  @Test
  void everyCleanRestartOfAPrunedCheckpointingNodeResumesTheTrustCheckpoint(@TempDir Path dir)
      throws Exception {
    Dirs dirs = new Dirs(dir);
    Files.createDirectories(dir);
    long blockNo = 0;
    long slot = 5;
    byte[] prev = BASE_HASH;
    int refusals = 0;
    for (int run = 0; run <= RESTARTS; run++) {
      try (Boot boot = new Boot(dirs, run == 0)) {
        if (run > 0) {
          if (boot.resume(dirs).isEmpty()) {
            refusals++;
          }
          assertDoesNotThrow(
              () -> SnapshotBoot.refuseGappedReplay(boot.db, boot.overlay.currentPoint()),
              "restart " + run + ": the store reaches the point the boot folds from");
        }
        // The volatile block above the settled tip is not durable (k=1, no fragment sidecar): the
        // follow resumes on the stored tip, as the node re-follows it from the network.
        Optional<StoredBlock> storedTip = boot.db.tip();
        if (storedTip.isPresent()) {
          blockNo = storedTip.get().blockNo() + 1;
          slot = storedTip.get().slotNo() + 10;
          prev = storedTip.get().hash();
        }
        for (int i = 0; i < BLOCKS_PER_RUN; i++, blockNo++, slot += 10) {
          boot.follow(blockNo, slot, prev);
          prev = boot.db.tip().orElseThrow().hash();
          if (i % 3 == 0) {
            boot.nonce.advance(boot.db); // the nonce thread's own 15 s cadence
          }
          if (i % 4 == 3) {
            boot.periodicTick();
            boot.prune();
          }
        }
        boot.shutdown(); // η is stale here: the last nonce tick was blocks ago
      }
    }
    assertEquals(0, refusals, RESTARTS + " clean restarts, every one a TRUST resume");
    try (Boot last = new Boot(dirs, false)) {
      assertTrue(
          last.db.firstSlot().orElseThrow() > 5L, "the store was pruned above the snapshot point");
    }
  }

  @Test
  void aStopWhileTheOverlayLagsTheStoreStillResumes(@TempDir Path dir) throws Exception {
    // Review M1: a SIGTERM during catch-up, when settled blocks are stored but not yet applied to
    // the overlay. η is sealed at no block above what the overlay applied, so all three agree.
    Dirs dirs = new Dirs(dir);
    Files.createDirectories(dir);
    byte[] prev = BASE_HASH;
    try (Boot boot = new Boot(dirs, true)) {
      for (int i = 0; i < BLOCKS_PER_RUN; i++) {
        if (i < BLOCKS_PER_RUN - 3) {
          boot.follow(i, 5 + 10L * i, prev);
        } else {
          boot.storeOnly(i, 5 + 10L * i, prev);
        }
        prev = boot.db.tip().orElseThrow().hash();
        if (i % 4 == 3) {
          boot.periodicTick();
        }
      }
      boot.shutdown();
    }
    try (Boot restart = new Boot(dirs, false)) {
      assertTrue(restart.resume(dirs).isPresent(), "η, overlay and ledger name one block");
    }
  }

  @Test
  void aSealTimeoutSkipsTheRewritesAndKeepsTheAlignedBundle(@TempDir Path dir) throws Exception {
    // Round-2 A: the seal worker is parked (the nonce monitor held, as a periodic pass mid-fold
    // holds it after a full fold), so the bound expires with no sealed block. The production
    // overlay/ledger steps must then skip their re-writes — persisting the overlay at the
    // durable tip, or folding the ledger checkpoint with no sealed block, would move files the
    // 60 s cadence left aligned — and the on-disk bundle must stay the aligned one:
    // LedgerCheckpointResume.validate accepts it on the next boot.
    Dirs dirs = new Dirs(dir);
    Files.createDirectories(dir);
    byte[] prev = BASE_HASH;
    long blockNo = 0;
    long slot = 5;
    // Phase 1: an aligned bundle on disk, as the 60 s cadence + a clean seal leave it.
    try (Boot boot = new Boot(dirs, true)) {
      for (int i = 0; i < BLOCKS_PER_RUN; i++, blockNo++, slot += 10) {
        boot.follow(blockNo, slot, prev);
        prev = boot.db.tip().orElseThrow().hash();
        if (i % 3 == 0) {
          boot.nonce.advance(boot.db);
        }
        if (i % 4 == 3) {
          boot.periodicTick();
        }
      }
      boot.shutdown();
      // Phase 2: more progress in memory only (applied, not persisted) — the stop that follows
      // must not move any on-disk file.
      for (int i = 0; i < 3; i++, blockNo++, slot += 10) {
        boot.follow(blockNo, slot, prev);
        prev = boot.db.tip().orElseThrow().hash();
      }
      long etaSlot = PraosNonceCheckpoint.readFrom(dirs.eta()).orElseThrow().slot();
      long ledgerSlot =
          LedgerCheckpointStore.load(dirs.root()).orElseThrow().settledPoint().slotNo();
      assertEquals(etaSlot, ledgerSlot, "phase 1 leaves η and σ aligned on disk");

      // The timed-out stop: a seal parked like a monitor-blocked seal, through the production
      // trio and the bounded runner with a short bound.
      CountDownLatch releaseSeal = new CountDownLatch(1);
      CountDownLatch sealExited = new CountDownLatch(1);
      AtomicReference<LongFunction<Optional<StoredBlock>>> stuckSeal =
          new AtomicReference<>(
              ceiling -> {
                try {
                  releaseSeal.await();
                } catch (InterruptedException interrupted) {
                  Thread.currentThread().interrupt();
                } finally {
                  sealExited.countDown();
                }
                return Optional.empty();
              });
      AtomicReference<ShutdownCheckpointAlignment.SealOutcome> outcome = new AtomicReference<>();
      int failed =
          FullNodeMain.runBoundedShutdownSteps(
              ServeStage.shutdownAlignmentSteps(
                  stuckSeal,
                  new AtomicReference<>(null),
                  boot.overlay,
                  new AtomicReference<>(boot.ledger),
                  boot.db,
                  outcome),
              Duration.ofSeconds(2));
      assertEquals(1, failed, "the parked seal times out and is counted");
      // Whatever the abandoned worker has published by now, it names no block: it was either
      // still parked (null → both steps read the timeout case) or just interrupted (attempted
      // but empty) — the same frozen skip decision either way, never a torn read.
      ShutdownCheckpointAlignment.SealOutcome published = outcome.get();
      assertTrue(
          published == null || published.sealed().isEmpty(), "no block was sealed");
      // Let the abandoned worker finish so its (lack of) writes is observed, then close.
      releaseSeal.countDown();
      assertTrue(
          sealExited.await(10, TimeUnit.SECONDS), "the abandoned seal worker runs to its end");
      assertEquals(
          new ShutdownCheckpointAlignment.SealOutcome(true, Optional.empty()),
          outcome.get(),
          "the late worker publishes attempted-but-empty: both steps read the same skip");
      assertEquals(
          etaSlot,
          PraosNonceCheckpoint.readFrom(dirs.eta()).orElseThrow().slot(),
          "no overlay/ledger re-write and no late η write moved any file");
      assertEquals(
          ledgerSlot,
          LedgerCheckpointStore.load(dirs.root()).orElseThrow().settledPoint().slotNo(),
          "the ledger checkpoint still names the sealed point");
    }
    // Phase 3: the next boot TRUST-resumes the untouched bundle.
    try (Boot restart = new Boot(dirs, false)) {
      Optional<LedgerCheckpointResume.Validated> validated = restart.resume(dirs);
      assertTrue(validated.isPresent(), "the timed-out stop keeps a TRUST-resumable bundle");
      assertEquals(
          PraosNonceCheckpoint.readFrom(dirs.eta()).orElseThrow().slot(),
          validated.get().settledPoint().slot(),
          "η, overlay and σ name one point");
    }
  }

  @Test
  void theUnalignedShutdownLeavesTheCheckpointsApart(@TempDir Path dir) throws Exception {
    // The order before the fix, on the same history: the restart is refused.
    Dirs dirs = new Dirs(dir);
    Files.createDirectories(dir);
    byte[] prev = BASE_HASH;
    try (Boot boot = new Boot(dirs, true)) {
      for (int i = 0; i < BLOCKS_PER_RUN; i++) {
        boot.follow(i, 5 + 10L * i, prev);
        prev = boot.db.tip().orElseThrow().hash();
        if (i % 3 == 0) {
          boot.nonce.advance(boot.db);
        }
        if (i % 4 == 3) {
          boot.periodicTick();
        }
      }
      boot.unalignedShutdown();
    }
    try (Boot restart = new Boot(dirs, false)) {
      assertTrue(restart.resume(dirs).isEmpty(), "the overlay frontier is past the checkpoint");
    }
  }

  // ── fixtures ──────────────────────────────────────────────────────────────────────────────────

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces seedNonces() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static LedgerStateTracker tracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  private static GovernanceTracker gov() {
    return new GovernanceTracker(
        GovState.EMPTY.withDRepActivity(DRepActivity.EMPTY), VoteDelegationState.EMPTY);
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(filled(32, 0xA0))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, (int) (0x30 + blockNo % 64)))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(filled(32, 0xEE))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] header(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash))
        .toByteArray();
  }

  /** A Conway block with one transaction paying {@code slot} lovelace to a fixed address. */
  private static byte[] block(byte[] header, long slot) {
    byte[] address = new byte[57];
    Arrays.fill(address, 1, 29, (byte) 0x11);
    Arrays.fill(address, 29, 57, (byte) 0x55);
    byte[] tx =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_000_000L + slot)
            .writeUInt(2)
            .writeUInt(170_000L)
            .toByteArray();
    byte[] bareHeader = BlockHeader.decode(header).rawHeader();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader)
        .writeArrayHeader(1)
        .writeEncoded(tx)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }
}
