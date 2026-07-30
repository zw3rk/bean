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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.anchor.AnchorArchiveJob;
import com.zw3rk.bean.index.anchor.AnchorMetadataParser;
import com.zw3rk.bean.index.anchor.AnchorResolver;
import com.zw3rk.bean.index.anchor.MetadataAnchorSink;
import com.zw3rk.bean.index.anchor.MetadataArchive;
import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.ProjectionBundleStore;
import com.zw3rk.bean.index.backend.ProjectionSeed;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexTrade;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.dex.PoolState;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class BeanIndexProjectionAssemblyTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] MINSWAP_V1_POOL_NFT =
      HEX.parseHex("0be55d262b29f564998ff81efe21bdc0022621c12f15af08d0f2ddb1");

  private static final ImmutableDbBackfill.BlockDecoder STUB_DECODER =
      sb ->
          Optional.of(
              new IngestBlock(
                  new IndexPoint(sb.point().slot(), sb.point().hash()),
                  sb.blockNumber(),
                  List.of()));

  @Test
  void restoredProjectionBundleSubscribesToLiveFollowAndRollback() throws Exception {
    IndexPoint base = Fixtures.point(100, 0xA1);
    ProjectionSeed seed = new ProjectionSeed(true, List.of(), Optional.of(emptyBundleAt(base)));
    ChainEventBus bus = new ChainEventBus();

    BeanIndexMain.RuntimeProjections projections =
        BeanIndexMain.assembleRuntimeProjections(
            Map.of("--backend", "lsm"), bus, new InMemoryIndex(), "preview", seed);

    assertEquals(
        10,
        bus.subscriberCount(),
        "handle, DEX pool, DEX trade, ledger, accounting, governance-tracker, committee-tracker,"
            + " withdrawal-tracker, tx-metadata, asset-metadata subscribers");
    assertTips(base, projections);

    IndexPoint live = Fixtures.point(200, 0xB2);
    bus.publish(new ChainEvent.RollForward(new IngestBlock(live, 2, List.of())));
    assertTips(live, projections);

    bus.publish(new ChainEvent.RollBackward(base));
    assertTips(base, projections);
  }

  @Test
  void assembledAccountingProjectionHasRatifyEnactmentInstalledMonitorDefault() throws Exception {
    // Task #75 (COV-P): the production wiring installs #71's RatifyEnactment on the accounting
    // projection, so it has threaded an enacted-action chain forward (GovRelation.ROOT on this
    // non-snapshot path). Absent before #75; present now — the "installed" seam.
    BeanIndexMain.RuntimeProjections projections =
        BeanIndexMain.assembleRuntimeProjections(
            Map.of("--backend", "lsm"),
            new ChainEventBus(),
            new InMemoryIndex(),
            "preview",
            ProjectionSeed.EMPTY);

    assertTrue(
        projections.accounting().enactedRelation().isPresent(),
        "RatifyEnactment installed by the production wiring (enacted-action chain threaded)");
    // Monitor-default with no snapshot/genesis raw pparams: the enactment is a clean no-op (no raw
    // array to enact over) and no served value changes.
    assertTrue(
        projections.accounting().rawProtocolParams().isEmpty(),
        "no raw pparams seeded here ⇒ enactment stays a no-op (served values unchanged)");
    assertTrue(
        projections.accounting().currentPool(Fixtures.hash28(0x55)).isEmpty(),
        "an unregistered pool must not acquire fabricated provider accounting");
    assertTrue(
        projections.accounting().committee().isEmpty(),
        "an unseeded committee remains honestly absent at the neutral wrapper boundary");
    assertTrue(
        projections
            .accounting()
            .actionTally(
                new com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId(
                    Fixtures.txId(0x66), 0))
            .isEmpty(),
        "an unknown action remains honestly absent at the neutral wrapper boundary");
  }

  @Test
  void nonEmptyRocksDbWithoutProjectionSeedMarksProjectionApisNotReady() throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of()));

    BeanIndexMain.RuntimeProjections projections =
        BeanIndexMain.assembleRuntimeProjections(
            Map.of("--backend", "rocksdb"),
            new ChainEventBus(),
            index,
            "preview",
            ProjectionSeed.EMPTY);

    assertFalse(projections.projectionApisReady());
  }

  @Test
  void rocksDbRuntimeProjectionBundlePersistsAndRestores(@TempDir Path dir) throws Exception {
    Map<String, String> opts = Map.of("--backend", "rocksdb", "--rocksdb-dir", dir.toString());
    IngestBlock block = new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of());

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ChainEventBus bus = new ChainEventBus();
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, bus, backend.liveIndex(), "preview", ProjectionSeed.EMPTY);

      new IndexIngestor(backend.liveIndex(), bus).ingest(new ChainEvent.RollForward(block));
      BeanIndexMain.persistRuntimeProjections(opts, backend.liveIndex(), "preview", projections);
    }

    try (IndexBackend reopened = new RocksDbBackendFactory().open(opts)) {
      assertTrue(reopened.projections().complete());
      assertEquals(Fixtures.point(100, 0xA1), reopened.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void rocksDbProjectionBundleRestorePreservesProjectionQuerySurfaces(@TempDir Path dir)
      throws Exception {
    Map<String, String> opts = Map.of("--backend", "rocksdb", "--rocksdb-dir", dir.toString());
    ProjectionFixture fixture = projectionFixture();
    ProjectionBundleStore.Bundle expected = foldProjectionOracle("mainnet", fixture.blocks());

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ChainEventBus bus = new ChainEventBus();
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, bus, backend.liveIndex(), "mainnet", ProjectionSeed.EMPTY);
      IndexIngestor ingestor = new IndexIngestor(backend.liveIndex(), bus);
      for (IngestBlock block : fixture.blocks()) {
        ingestor.ingest(new ChainEvent.RollForward(block));
      }
      BeanIndexMain.persistRuntimeProjections(opts, backend.liveIndex(), "mainnet", projections);
    }

    try (IndexBackend reopened = new RocksDbBackendFactory().open(opts)) {
      ProjectionBundleStore.Bundle restored = reopened.projections().bundle().orElseThrow();
      assertProjectionQuerySurfacesMatch(expected, restored, fixture);
    }
  }

  @Test
  void rocksDbProjectionRepairReplaysImmutableDbTailToBackendTip(@TempDir Path dir)
      throws Exception {
    Path rocks = dir.resolve("rocks");
    Path immutable = dir.resolve("immutable");
    IndexPoint base = Fixtures.point(100, 0xA1);
    IndexPoint tip = Fixtures.point(200, 0xB2);
    ProjectionBundleStore.Bundle stale = emptyBundleAt(base);

    try (RocksDbIndex index = RocksDbIndex.open(rocks)) {
      index.apply(new IngestBlock(base, 1, List.of()));
      index.apply(new IngestBlock(tip, 2, List.of()));
    }
    RocksDbBackendFactory.writeProjectionBundle(
        rocks, "preview", immutable.toString(), base, stale);
    try (ImmutableDb db = new ImmutableDb(immutable)) {
      db.append(1, base.slot(), base.hash(), new byte[] {1}, new byte[] {2});
      db.append(2, tip.slot(), tip.hash(), new byte[] {1}, new byte[] {2});
    }

    try (RocksDbIndex index = RocksDbIndex.open(rocks)) {
      ProjectionSeed repaired =
          RocksDbProjectionRepair.repairStaleBundle(
              Map.of("--immutabledb", immutable.toString()),
              rocks,
              index,
              "preview",
              stale,
              base,
              tip,
              STUB_DECODER);
      assertTrue(repaired.complete());
      assertEquals(tip, repaired.bundle().orElseThrow().tip());
    }

    try (IndexBackend reopened =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", rocks.toString()))) {
      assertTrue(reopened.projections().complete());
      assertEquals(tip, reopened.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void rocksDbProjectionRebuildReplaysOriginRetainedImmutableDbToRolledBackTip(@TempDir Path dir)
      throws Exception {
    Path rocks = dir.resolve("rocks");
    Path immutable = dir.resolve("immutable");
    IndexPoint base = Fixtures.point(100, 0xA1);
    IndexPoint abandoned = Fixtures.point(200, 0xB2);

    try (RocksDbIndex index = RocksDbIndex.open(rocks)) {
      index.apply(new IngestBlock(base, 0, List.of()));
      index.apply(new IngestBlock(abandoned, 1, List.of()));
      index.rollbackTo(base);
    }
    RocksDbBackendFactory.writeProjectionBundle(
        rocks, "preview", immutable.toString(), abandoned, emptyBundleAt(abandoned));
    try (ImmutableDb db = new ImmutableDb(immutable)) {
      db.append(0, base.slot(), base.hash(), new byte[] {1}, new byte[] {2});
      db.append(1, abandoned.slot(), abandoned.hash(), new byte[] {1}, new byte[] {2});
    }

    try (RocksDbIndex index = RocksDbIndex.open(rocks)) {
      ProjectionSeed rebuilt =
          RocksDbProjectionRepair.rebuildBundleToTip(
              Map.of("--immutabledb", immutable.toString()),
              rocks,
              index,
              "preview",
              base,
              STUB_DECODER);
      assertTrue(rebuilt.complete());
      assertEquals(base, rebuilt.bundle().orElseThrow().tip());
    }

    try (IndexBackend reopened =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", rocks.toString()))) {
      assertTrue(reopened.projections().complete());
      assertEquals(base, reopened.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void rocksDbProjectionRebuildRequiresOriginRetainedImmutableDb(@TempDir Path dir)
      throws Exception {
    Path rocks = dir.resolve("rocks");
    Path immutable = dir.resolve("immutable");
    IndexPoint target = Fixtures.point(100, 0xA1);
    try (ImmutableDb db = new ImmutableDb(immutable)) {
      db.append(10, target.slot(), target.hash(), new byte[] {1}, new byte[] {2});
    }
    try (RocksDbIndex index = RocksDbIndex.open(rocks)) {
      assertThrows(
          IllegalStateException.class,
          () ->
              RocksDbProjectionRepair.rebuildBundleToTip(
                  Map.of("--immutabledb", immutable.toString()),
                  rocks,
                  index,
                  "preview",
                  target,
                  STUB_DECODER));
    }
  }

  @Test
  void rocksDbProjectionCheckpointsDuringLiveRollForward(@TempDir Path dir) throws Exception {
    Map<String, String> opts =
        Map.of(
            "--backend",
            "rocksdb",
            "--rocksdb-dir",
            dir.toString(),
            "--rocksdb-projection-checkpoint-slots",
            "1",
            "--rocksdb-projection-checkpoint-sec",
            "0");
    IngestBlock block = new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of());

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ChainEventBus bus = new ChainEventBus();
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, bus, backend.liveIndex(), "preview", ProjectionSeed.EMPTY);
      try (AutoCloseable ignored =
          BeanIndexMain.subscribeRuntimeProjectionCheckpoints(
              opts, bus, backend.liveIndex(), "preview", projections)) {
        new IndexIngestor(backend.liveIndex(), bus).ingest(new ChainEvent.RollForward(block));
      }
    }

    try (IndexBackend reopened = new RocksDbBackendFactory().open(opts)) {
      assertTrue(reopened.projections().complete());
      assertEquals(Fixtures.point(100, 0xA1), reopened.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void rocksDbProjectionCheckpointPersistsLiveRollbackTarget(@TempDir Path dir) throws Exception {
    Map<String, String> opts =
        Map.of(
            "--backend",
            "rocksdb",
            "--rocksdb-dir",
            dir.toString(),
            "--rocksdb-projection-checkpoint-slots",
            "100000",
            "--rocksdb-projection-checkpoint-sec",
            "0");
    IngestBlock base = new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of());
    IngestBlock tip = new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of());

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ChainEventBus bus = new ChainEventBus();
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, bus, backend.liveIndex(), "preview", ProjectionSeed.EMPTY);
      try (AutoCloseable ignored =
          BeanIndexMain.subscribeRuntimeProjectionCheckpoints(
              opts, bus, backend.liveIndex(), "preview", projections)) {
        IndexIngestor ingestor = new IndexIngestor(backend.liveIndex(), bus);
        ingestor.ingest(new ChainEvent.RollForward(base));
        ingestor.ingest(new ChainEvent.RollForward(tip));
        ingestor.ingest(new ChainEvent.RollBackward(base.point()));

        assertTips(base.point(), projections);
        assertTrue(projections.projectionApisReady());
      }
    }

    try (IndexBackend reopened = new RocksDbBackendFactory().open(opts)) {
      assertTrue(reopened.projections().complete());
      assertEquals(base.point(), reopened.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void rocksDbProjectionCheckpointRollbackPreservesProjectionQuerySurfaceParity(@TempDir Path dir)
      throws Exception {
    Map<String, String> opts =
        Map.of(
            "--backend",
            "rocksdb",
            "--rocksdb-dir",
            dir.toString(),
            "--rocksdb-projection-checkpoint-slots",
            "100000",
            "--rocksdb-projection-checkpoint-sec",
            "0");
    ProjectionFixture fixture = projectionFixture();
    List<IngestBlock> canonical = fixture.blocks().subList(0, 3);
    IndexPoint rollbackTarget = canonical.getLast().point();
    ProjectionBundleStore.Bundle expected = foldProjectionOracle("mainnet", canonical);

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ChainEventBus bus = new ChainEventBus();
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, bus, backend.liveIndex(), "mainnet", ProjectionSeed.EMPTY);
      try (AutoCloseable ignored =
          BeanIndexMain.subscribeRuntimeProjectionCheckpoints(
              opts, bus, backend.liveIndex(), "mainnet", projections)) {
        IndexIngestor ingestor = new IndexIngestor(backend.liveIndex(), bus);
        for (IngestBlock block : fixture.blocks()) {
          ingestor.ingest(new ChainEvent.RollForward(block));
        }
        ingestor.ingest(new ChainEvent.RollBackward(rollbackTarget));

        assertTrue(projections.projectionApisReady());
        assertProjectionQuerySurfacesMatch(expected, projections.snapshotBundle(), fixture);
      }
    }

    try (IndexBackend reopened = new RocksDbBackendFactory().open(opts)) {
      assertTrue(reopened.projections().complete());
      assertProjectionQuerySurfacesMatch(
          expected, reopened.projections().bundle().orElseThrow(), fixture);
    }
  }

  @Test
  void restoredProjectionCheckpointRollbackMismatchMarksProjectionApisNotReady(@TempDir Path dir)
      throws Exception {
    Path rocks = dir.resolve("rocks");
    Map<String, String> opts =
        Map.of(
            "--backend",
            "rocksdb",
            "--rocksdb-dir",
            rocks.toString(),
            "--rocksdb-projection-checkpoint-slots",
            "100000",
            "--rocksdb-projection-checkpoint-sec",
            "0");
    IngestBlock base = new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of());
    IngestBlock tip = new IngestBlock(Fixtures.point(200, 0xB2), 2, List.of());
    try (RocksDbIndex index = RocksDbIndex.open(rocks)) {
      index.apply(base);
      index.apply(tip);
    }
    RocksDbBackendFactory.writeProjectionBundle(
        rocks, "preview", null, tip.point(), emptyBundleAt(tip.point()));

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ChainEventBus bus = new ChainEventBus();
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, bus, backend.liveIndex(), "preview", backend.projections());
      assertTrue(projections.projectionApisReady());
      try (AutoCloseable ignored =
          BeanIndexMain.subscribeRuntimeProjectionCheckpoints(
              opts, bus, backend.liveIndex(), "preview", projections)) {
        new IndexIngestor(backend.liveIndex(), bus)
            .ingest(new ChainEvent.RollBackward(base.point()));

        assertFalse(projections.projectionApisReady());
      }
    }
  }

  @Test
  void restoredProjectionCheckpointRollbackRebuildsFromImmutableDb(@TempDir Path dir)
      throws Exception {
    Path rocks = dir.resolve("rocks");
    Path immutable = dir.resolve("immutable");
    Map<String, String> opts =
        Map.of(
            "--backend",
            "rocksdb",
            "--rocksdb-dir",
            rocks.toString(),
            "--immutabledb",
            immutable.toString(),
            "--rocksdb-projection-checkpoint-slots",
            "100000",
            "--rocksdb-projection-checkpoint-sec",
            "0");
    IngestBlock base = new IngestBlock(Fixtures.point(100, 0xA1), 0, List.of());
    IngestBlock abandoned = new IngestBlock(Fixtures.point(200, 0xB2), 1, List.of());
    try (RocksDbIndex index = RocksDbIndex.open(rocks)) {
      index.apply(base);
      index.apply(abandoned);
    }
    RocksDbBackendFactory.writeProjectionBundle(
        rocks,
        "preview",
        immutable.toString(),
        abandoned.point(),
        emptyBundleAt(abandoned.point()));
    try (ImmutableDb db = new ImmutableDb(immutable)) {
      byte[] blockBytes = validAllEraBlockBytes();
      db.append(0, base.point().slot(), base.point().hash(), new byte[] {1}, blockBytes);
      db.append(1, abandoned.point().slot(), abandoned.point().hash(), new byte[] {1}, blockBytes);
    }

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ChainEventBus bus = new ChainEventBus();
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, bus, backend.liveIndex(), "preview", backend.projections());
      assertTrue(projections.projectionApisReady());
      try (AutoCloseable ignored =
          BeanIndexMain.subscribeRuntimeProjectionCheckpoints(
              opts, bus, backend.liveIndex(), "preview", projections)) {
        new IndexIngestor(backend.liveIndex(), bus)
            .ingest(new ChainEvent.RollBackward(base.point()));

        assertTrue(projections.projectionApisReady());
        assertEquals(base.point(), projections.snapshotBundle().tip());
      }
    }

    try (IndexBackend reopened =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", rocks.toString()))) {
      assertEquals(base.point(), reopened.liveIndex().tip().orElseThrow());
      assertEquals(base.point(), reopened.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void restoredProjectionCheckpointRollbackToOriginClearsProjectionBundle(@TempDir Path dir)
      throws Exception {
    Path rocks = dir.resolve("rocks");
    Map<String, String> opts =
        Map.of(
            "--backend",
            "rocksdb",
            "--rocksdb-dir",
            rocks.toString(),
            "--rocksdb-projection-checkpoint-slots",
            "100000",
            "--rocksdb-projection-checkpoint-sec",
            "0");
    IngestBlock base = new IngestBlock(Fixtures.point(100, 0xA1), 0, List.of());
    try (RocksDbIndex index = RocksDbIndex.open(rocks)) {
      index.apply(base);
    }
    RocksDbBackendFactory.writeProjectionBundle(
        rocks, "preview", null, base.point(), emptyBundleAt(base.point()));

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ChainEventBus bus = new ChainEventBus();
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, bus, backend.liveIndex(), "preview", backend.projections());
      assertTrue(projections.projectionApisReady());
      try (AutoCloseable ignored =
          BeanIndexMain.subscribeRuntimeProjectionCheckpoints(
              opts, bus, backend.liveIndex(), "preview", projections)) {
        new IndexIngestor(backend.liveIndex(), bus).ingest(new ChainEvent.RollBackwardToOrigin());

        assertTrue(projections.projectionApisReady());
        assertNull(projections.snapshotBundle().tip());
      }
    }

    try (IndexBackend reopened =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", rocks.toString()))) {
      assertTrue(reopened.liveIndex().tip().isEmpty());
      assertTrue(reopened.projections().bundle().isEmpty());
    }
  }

  @Test
  void initialAnchorReconcileDoesNotBlockRuntimeAssembly() throws Exception {
    CountDownLatch fetchEntered = new CountDownLatch(1);
    CountDownLatch releaseFetch = new CountDownLatch(1);
    LedgerProjection projection = projectionWithPoolAnchor();
    AnchorArchiveJob job =
        new AnchorArchiveJob(
            (url, hash) -> {
              fetchEntered.countDown();
              try {
                releaseFetch.await(5, TimeUnit.SECONDS);
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              }
              return new AnchorResolver.Result(AnchorResolver.Verdict.UNFETCHABLE, null);
            },
            (key, bytes) -> {},
            new MetadataAnchorSink() {
              @Override
              public void accept(MetadataArchive.ArchiveRow row) {}

              @Override
              public void flush() {}
            },
            AnchorMetadataParser.standard());

    Thread reconcile =
        assertTimeoutPreemptively(
            Duration.ofMillis(250),
            () -> BeanIndexMain.startInitialAnchorReconcile(job, projection, "preview"));

    assertTrue(fetchEntered.await(1, TimeUnit.SECONDS), "reconcile started in the background");
    assertTrue(reconcile.isAlive(), "blocked fetcher stays off the caller thread");
    releaseFetch.countDown();
    reconcile.join(1_000);
    assertFalse(reconcile.isAlive(), "reconcile exits after the fetcher unblocks");
  }

  @Test
  void rollForwardArchiveUsesOnlyBlockLocalAnchors() {
    int[] calls = {0};
    AtomicReference<List<MetadataArchive.AnchorRecord>> batch = new AtomicReference<>(List.of());

    boolean emptyArchived =
        BeanIndexMain.archiveBlockAnchors(
            (records, now) -> {
              calls[0]++;
              batch.set(records);
            },
            new IngestBlock(Fixtures.point(100, 0xA1), 1, List.of()),
            "preview",
            1L);

    assertFalse(emptyArchived, "no archive run for a block with no anchor records");
    assertEquals(0, calls[0]);

    boolean anchorArchived =
        BeanIndexMain.archiveBlockAnchors(
            (records, now) -> {
              calls[0]++;
              batch.set(records);
            },
            blockWithPoolAnchor(),
            "preview",
            2L);

    assertTrue(anchorArchived, "anchor-bearing blocks are archived");
    assertEquals(1, calls[0]);
    assertEquals(1, batch.get().size(), "only the current block's anchor is passed to the job");
    assertEquals("pool", batch.get().get(0).kind());
  }

  @Test
  void asyncBlockAnchorArchiveDoesNotBlockIngestCaller() throws Exception {
    CountDownLatch archiveEntered = new CountDownLatch(1);
    CountDownLatch releaseArchive = new CountDownLatch(1);
    try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
      boolean submitted =
          assertTimeoutPreemptively(
              Duration.ofMillis(250),
              () ->
                  BeanIndexMain.archiveBlockAnchorsAsync(
                      executor,
                      (records, now) -> {
                        archiveEntered.countDown();
                        try {
                          releaseArchive.await(5, TimeUnit.SECONDS);
                        } catch (InterruptedException e) {
                          Thread.currentThread().interrupt();
                        }
                      },
                      blockWithPoolAnchor(),
                      "preview",
                      2L));

      assertTrue(submitted, "anchor-bearing block submits archive work");
      assertTrue(archiveEntered.await(1, TimeUnit.SECONDS), "archive work starts in background");
      releaseArchive.countDown();
    }
  }

  @Test
  void immutableBackfillDefersAnchorArchiveUntilEnabled(@TempDir Path dir) throws Exception {
    Path jsonl = dir.resolve("metadata_anchor.jsonl");
    Path blobs = dir.resolve("blobs");
    ChainEventBus bus = new ChainEventBus();
    InMemoryIndex index = new InMemoryIndex();
    BeanIndexMain.RuntimeProjections projections =
        BeanIndexMain.assembleRuntimeProjections(
            Map.of(
                "--backend",
                "lsm",
                "--immutabledb",
                dir.resolve("immutable").toString(),
                "--anchor-archive-jsonl",
                jsonl.toString(),
                "--anchor-blob-dir",
                blobs.toString()),
            bus,
            index,
            "preview",
            ProjectionSeed.EMPTY);

    assertFalse(Files.exists(jsonl), "backfill assembly does not open the archive sink");
    assertFalse(Files.exists(blobs), "backfill assembly does not prepare the blob store");

    IngestBlock historical = blockWithBlockedPoolAnchor(Fixtures.point(120, 0xAC), 0x22);
    new IndexIngestor(index, bus).ingestBackfill(historical);

    assertEquals(historical.point(), projections.ledgerProjection().tip().orElseThrow());
    Thread.sleep(100);
    assertFalse(Files.exists(jsonl), "backfill does not queue archive work");
    assertFalse(Files.exists(blobs), "backfill does not touch the blob store");

    projections.enableAnchorArchive();

    assertTimeoutPreemptively(
        Duration.ofSeconds(2),
        () -> {
          while (Files.size(jsonl) == 0) {
            Thread.sleep(10);
          }
        });
    assertTrue(Files.readString(jsonl).contains("\"hash_verified\":\"UNFETCHABLE\""));
  }

  private record ProjectionFixture(
      String handle,
      long querySlot,
      String dexPoolId,
      byte[] poolId,
      Credential staker,
      Credential drep,
      Governance.GovActionId actionId,
      Governance.Voter voter,
      List<IngestBlock> blocks) {
    private ProjectionFixture {
      poolId = poolId.clone();
      blocks = List.copyOf(blocks);
    }

    @Override
    public byte[] poolId() {
      return poolId.clone();
    }
  }

  private static ProjectionFixture projectionFixture() {
    byte[] holder = Fixtures.baseAddress(0x05, 0x06);
    AssetId handleNft =
        new AssetId(AdaHandle.mainnetPolicy(), AdaHandle.classicAssetName("cardano"));
    String dexPoolId = HEX.formatHex("pool-a".getBytes(StandardCharsets.UTF_8));
    byte[] poolId = Fixtures.hash28(0x0B);
    byte[] vrf = Fixtures.hash32(0x0C);
    byte[] owner = Fixtures.hash28(0x77);
    Credential drep = Credential.keyHash(Fixtures.hash28(0x0D));
    Credential staker = Credential.keyHash(Fixtures.hash28(0x0E));
    Cert.PoolRegister.MetadataRef poolMeta =
        new Cert.PoolRegister.MetadataRef("https://pool.example/meta.json", Fixtures.hash32(0x0D));
    Cert.PoolRegister poolRegistration =
        new Cert.PoolRegister(
            poolId,
            vrf,
            poolMeta,
            1_000_000L,
            340L,
            0.03,
            Fixtures.bytes(29, 0x44),
            List.of(owner),
            List.of("relay.example"));
    Cert.Anchor proposalAnchor =
        new Cert.Anchor("https://prop.example/rationale", Fixtures.hash32(0x22));
    Cert.Anchor voteAnchor = new Cert.Anchor("https://vote.example/why", Fixtures.hash32(0x24));
    Governance.Voter voter = new Governance.Voter(Governance.Role.DREP_KEY, Fixtures.hash28(0x44));
    Governance.GovActionId actionId = new Governance.GovActionId(Fixtures.txId(0x31), 0);
    Transaction govTx =
        Fixtures.txGov(
            0x31,
            new Governance.TxGovernance(
                List.of(
                    new Governance.ProposalProcedure(
                        1_000_000L,
                        Fixtures.bytes(29, 0xE0),
                        new Governance.GovAction.InfoAction(),
                        Optional.of(proposalAnchor))),
                Map.of(voter, Map.of(actionId, Governance.Vote.YES)),
                Map.of(voter, Map.of(actionId, voteAnchor))));
    IngestBlock handleBlock =
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txMint(
                        0x20,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(holder, 2_000_000L, Fixtures.oneAsset(handleNft, 1))),
                        Fixtures.oneAsset(handleNft, 1)))));
    IngestBlock ledgerBlock =
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x30,
                        List.of(
                            poolRegistration,
                            new Cert.RegDRep(drep, 500L),
                            new Cert.DelegStaking(staker, new Cert.Delegatee.Stake(poolId))))),
                Fixtures.btxStateEvents(govTx)));
    IngestBlock dexBlock = dexPoolBlock(300, 0xC3, 3, 0x40, "pool-a", 1_000_000L, 1000L);
    IngestBlock dexTradeBlock = dexPoolBlock(400, 0xD4, 4, 0x41, "pool-a", 1_100_000L, 900L);
    return new ProjectionFixture(
        "cardano",
        400,
        dexPoolId,
        poolId,
        staker,
        drep,
        actionId,
        voter,
        List.of(handleBlock, ledgerBlock, dexBlock, dexTradeBlock));
  }

  private static ProjectionBundleStore.Bundle foldProjectionOracle(
      String network, List<IngestBlock> blocks) throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    ChainEventBus bus = new ChainEventBus();
    BeanIndexMain.RuntimeProjections projections =
        BeanIndexMain.assembleRuntimeProjections(
            Map.of("--backend", "snapshot"), bus, index, network, ProjectionSeed.EMPTY);
    IndexIngestor ingestor = new IndexIngestor(index, bus);
    for (IngestBlock block : blocks) {
      ingestor.ingest(new ChainEvent.RollForward(block));
    }
    return projections.snapshotBundle();
  }

  private static void assertProjectionQuerySurfacesMatch(
      ProjectionBundleStore.Bundle expected,
      ProjectionBundleStore.Bundle actual,
      ProjectionFixture fixture) {
    assertEquals(expected.tip(), actual.tip());

    HandleIndex expectedHandles = handleIndex(expected);
    HandleIndex actualHandles = handleIndex(actual);
    assertEquals(expectedHandles.tip(), actualHandles.tip());
    assertEquals(expectedHandles.handleCount(), actualHandles.handleCount());
    assertHandleMovesEqual(
        expectedHandles.historyOf(fixture.handle()), actualHandles.historyOf(fixture.handle()));
    assertOptionalBytesEquals(
        expectedHandles.resolveAt(fixture.handle(), fixture.querySlot()),
        actualHandles.resolveAt(fixture.handle(), fixture.querySlot()));
    assertOptionalBytesEquals(
        expectedHandles.resolveCurrent(fixture.handle()),
        actualHandles.resolveCurrent(fixture.handle()));

    DexPoolTracker expectedPools = dexPools(expected);
    DexPoolTracker actualPools = dexPools(actual);
    assertEquals(expectedPools.tip(), actualPools.tip());
    assertEquals(expectedPools.poolCount(), actualPools.poolCount());
    assertOptionalPoolStateEquals(
        expectedPools.latest(fixture.dexPoolId()), actualPools.latest(fixture.dexPoolId()));

    DexTradeTracker expectedTrades = dexTrades(expected);
    DexTradeTracker actualTrades = dexTrades(actual);
    assertEquals(expectedTrades.tip(), actualTrades.tip());
    assertEquals(expectedTrades.pairs(), actualTrades.pairs());
    for (String pair : expectedTrades.pairs()) {
      assertEquals(expectedTrades.volume(pair), actualTrades.volume(pair));
      assertDexTradesEqual(expectedTrades.recentTrades(pair), actualTrades.recentTrades(pair));
    }

    LedgerProjection expectedLedger = ledger(expected);
    LedgerProjection actualLedger = ledger(actual);
    String poolHex = HEX.formatHex(fixture.poolId());
    assertEquals(expectedLedger.tip(), actualLedger.tip());
    assertEquals(expectedLedger.registeredPoolCount(), actualLedger.registeredPoolCount());
    assertOptionalBytesEquals(
        expectedLedger.poolVrf(fixture.poolId()), actualLedger.poolVrf(fixture.poolId()));
    assertMetadataRefEquals(
        expectedLedger.poolMetadata(fixture.poolId()), actualLedger.poolMetadata(fixture.poolId()));
    assertPoolParamsEquals(
        expectedLedger.poolParams().get(poolHex), actualLedger.poolParams().get(poolHex));
    assertOptionalBytesEquals(
        expectedLedger.delegationOf(neutral(fixture.staker())),
        actualLedger.delegationOf(neutral(fixture.staker())));
    assertEquals(
        expectedLedger.isRegisteredDRep(neutral(fixture.drep())),
        actualLedger.isRegisteredDRep(neutral(fixture.drep())));
    assertEquals(expectedLedger.drepCount(), actualLedger.drepCount());
    assertEquals(expectedLedger.tabledProposalCount(), actualLedger.tabledProposalCount());
    assertProposalEquals(
        expectedLedger.governance().proposal(neutral(fixture.actionId())),
        actualLedger.governance().proposal(neutral(fixture.actionId())));
    assertEquals(
        expectedLedger
            .governance()
            .votesFor(neutral(fixture.actionId()))
            .get(neutral(fixture.voter())),
        actualLedger
            .governance()
            .votesFor(neutral(fixture.actionId()))
            .get(neutral(fixture.voter())));
    assertAnchorMapEquals(expectedLedger.proposalAnchors(), actualLedger.proposalAnchors());
    assertAnchorMapEquals(expectedLedger.constitutionAnchors(), actualLedger.constitutionAnchors());
    assertAnchorMapEquals(expectedLedger.voteAnchors(), actualLedger.voteAnchors());
  }

  private static HandleIndex handleIndex(ProjectionBundleStore.Bundle bundle) {
    HandleIndex index = new HandleIndex();
    index.restore(bundle.handles());
    return index;
  }

  private static DexPoolTracker dexPools(ProjectionBundleStore.Bundle bundle) {
    DexPoolTracker tracker = new DexPoolTracker();
    tracker.restore(bundle.dexPools());
    return tracker;
  }

  private static DexTradeTracker dexTrades(ProjectionBundleStore.Bundle bundle) {
    DexTradeTracker tracker = new DexTradeTracker();
    tracker.restore(bundle.dexTrades());
    return tracker;
  }

  private static LedgerProjection ledger(ProjectionBundleStore.Bundle bundle) {
    LedgerProjection projection = new LedgerProjection();
    projection.restore(bundle.ledger());
    return projection;
  }

  private static void assertOptionalBytesEquals(
      Optional<byte[]> expected, Optional<byte[]> actual) {
    assertEquals(expected.isPresent(), actual.isPresent());
    expected.ifPresent(bytes -> assertArrayEquals(bytes, actual.orElseThrow()));
  }

  private static void assertHandleMovesEqual(
      List<HandleIndex.Move> expected, List<HandleIndex.Move> actual) {
    assertEquals(expected.size(), actual.size());
    for (int i = 0; i < expected.size(); i++) {
      assertEquals(expected.get(i).slot(), actual.get(i).slot());
      assertArrayEquals(expected.get(i).address(), actual.get(i).address());
    }
  }

  private static void assertOptionalPoolStateEquals(
      Optional<PoolState> expected, Optional<PoolState> actual) {
    assertEquals(expected.isPresent(), actual.isPresent());
    expected.ifPresent(pool -> assertPoolStateEquals(pool, actual.orElseThrow()));
  }

  private static void assertPoolStateEquals(PoolState expected, PoolState actual) {
    assertEquals(expected.dex(), actual.dex());
    assertEquals(expected.poolId(), actual.poolId());
    assertOptionalAssetEquals(expected.assetA(), actual.assetA());
    assertEquals(expected.reserveA(), actual.reserveA());
    assertOptionalAssetEquals(expected.assetB(), actual.assetB());
    assertEquals(expected.reserveB(), actual.reserveB());
    assertEquals(expected.feeNumerator(), actual.feeNumerator());
    assertEquals(expected.feeDenominator(), actual.feeDenominator());
    assertEquals(expected.bidFeeNumerator(), actual.bidFeeNumerator());
    assertEquals(expected.bidFeeDenominator(), actual.bidFeeDenominator());
    assertEquals(expected.askFeeNumerator(), actual.askFeeNumerator());
    assertEquals(expected.askFeeDenominator(), actual.askFeeDenominator());
    assertEquals(expected.slot(), actual.slot());
    assertEquals(expected.blockNo(), actual.blockNo());
    assertEquals(expected.txId(), actual.txId());
  }

  private static void assertDexTradesEqual(List<DexTrade> expected, List<DexTrade> actual) {
    assertEquals(expected.size(), actual.size());
    for (int i = 0; i < expected.size(); i++) {
      assertDexTradeEquals(expected.get(i), actual.get(i));
    }
  }

  private static void assertDexTradeEquals(DexTrade expected, DexTrade actual) {
    assertEquals(expected.dex(), actual.dex());
    assertEquals(expected.poolId(), actual.poolId());
    assertOptionalAssetEquals(expected.assetIn(), actual.assetIn());
    assertEquals(expected.amountIn(), actual.amountIn());
    assertOptionalAssetEquals(expected.assetOut(), actual.assetOut());
    assertEquals(expected.amountOut(), actual.amountOut());
    assertEquals(expected.slot(), actual.slot());
    assertEquals(expected.blockNo(), actual.blockNo());
    assertEquals(expected.txId(), actual.txId());
    assertEquals(expected.orderDetail(), actual.orderDetail());
  }

  private static void assertOptionalAssetEquals(
      Optional<com.zw3rk.bean.kalxas.model.AssetId> expected,
      Optional<com.zw3rk.bean.kalxas.model.AssetId> actual) {
    assertEquals(expected.isPresent(), actual.isPresent());
    expected.ifPresent(asset -> assertAssetEquals(asset, actual.orElseThrow()));
  }

  private static void assertAssetEquals(
      com.zw3rk.bean.kalxas.model.AssetId expected,
      com.zw3rk.bean.kalxas.model.AssetId actual) {
    assertArrayEquals(expected.policyId(), actual.policyId());
    assertArrayEquals(expected.assetName(), actual.assetName());
  }

  private static void assertMetadataRefEquals(Optional<Anchor> expected, Optional<Anchor> actual) {
    assertEquals(expected.isPresent(), actual.isPresent());
    expected.ifPresent(metadata -> assertMetadataRefEquals(metadata, actual.orElseThrow()));
  }

  private static void assertMetadataRefEquals(Anchor expected, Anchor actual) {
    assertEquals(expected.url(), actual.url());
    assertArrayEquals(expected.hash(), actual.hash());
  }

  private static void assertPoolParamsEquals(
      LedgerProjection.PoolParams expected, LedgerProjection.PoolParams actual) {
    if (expected == null) {
      assertNull(actual);
      return;
    }
    assertEquals(expected.pledge(), actual.pledge());
    assertEquals(expected.cost(), actual.cost());
    assertEquals(expected.margin(), actual.margin());
    assertArrayEquals(expected.rewardAccount(), actual.rewardAccount());
    assertByteListsEqual(expected.owners(), actual.owners());
    assertEquals(expected.relays(), actual.relays());
    assertEquals(expected.retiredEpoch(), actual.retiredEpoch());
  }

  private static void assertByteListsEqual(List<byte[]> expected, List<byte[]> actual) {
    assertEquals(expected.size(), actual.size());
    for (int i = 0; i < expected.size(); i++) {
      assertArrayEquals(expected.get(i), actual.get(i));
    }
  }

  private static void assertProposalEquals(
      Optional<com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Proposal> expected,
      Optional<com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Proposal> actual) {
    assertEquals(expected.isPresent(), actual.isPresent());
    if (expected.isEmpty()) {
      return;
    }
    var left = expected.orElseThrow();
    var right = actual.orElseThrow();
    assertEquals(left.deposit(), right.deposit());
    assertArrayEquals(left.rewardAccount(), right.rewardAccount());
    assertEquals(left.action().getClass(), right.action().getClass());
    assertAnchorEquals(left.anchor(), right.anchor());
  }

  private static void assertAnchorMapEquals(
      Map<String, com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor>
          expected,
      Map<String, com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor>
          actual) {
    assertEquals(expected.keySet(), actual.keySet());
    expected.forEach((key, anchor) -> assertAnchorEquals(anchor, actual.get(key)));
  }

  private static void assertAnchorEquals(
      Optional<com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor> expected,
      Optional<com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor> actual) {
    assertEquals(expected.isPresent(), actual.isPresent());
    expected.ifPresent(anchor -> assertAnchorEquals(anchor, actual.orElseThrow()));
  }

  private static void assertAnchorEquals(
      com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor expected,
      com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor actual) {
    assertEquals(expected.url(), actual.url());
    assertArrayEquals(expected.hash(), actual.hash());
  }

  private static void assertTips(
      IndexPoint expected, BeanIndexMain.RuntimeProjections projections) {
    assertEquals(expected, projections.handleIndex().tip().orElseThrow());
    assertEquals(expected, projections.dexPools().tip().orElseThrow());
    assertEquals(expected, projections.dexTrades().tip().orElseThrow());
    assertEquals(expected, projections.ledgerProjection().tip().orElseThrow());
  }

  private static com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential
      neutral(Credential credential) {
    return new com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential(
        credential.isScript(), credential.hash());
  }

  private static com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId neutral(
      Governance.GovActionId actionId) {
    return new com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId(
        actionId.txId(), actionId.index());
  }

  private static com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter neutral(
      Governance.Voter voter) {
    return new com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter(
        com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Role.valueOf(
            voter.role().name()),
        voter.hash());
  }

  private static ProjectionBundleStore.Bundle emptyBundleAt(IndexPoint tip) {
    return new ProjectionBundleStore.Bundle(
        new HandleIndex.Snapshot(AdaHandle.allPolicies(), tip, Map.of()),
        new DexPoolTracker.Snapshot(tip, Map.of()),
        new DexTradeTracker.Snapshot(tip, Map.of(), Map.of(), Map.of()),
        new LedgerProjection.Snapshot(
            tip,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Set.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            LedgerProjection.GovernanceState.EMPTY));
  }

  private static IngestBlock dexPoolBlock(
      long slot, int hashFill, long blockNo, int txid, String poolId, long ada, long reserve) {
    AssetId min = Fixtures.asset(0x0B, "MIN");
    MultiAsset value =
        new MultiAsset(
            Map.of(
                new AssetId(MINSWAP_V1_POOL_NFT, poolId.getBytes(StandardCharsets.UTF_8)),
                BigInteger.ONE,
                min,
                BigInteger.valueOf(reserve)));
    Transaction.Output out = Fixtures.assetOut(Fixtures.baseAddress(0x09, 0x09), ada, value);
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(Fixtures.btxStateEvents(Fixtures.tx(txid, List.of(), List.of(out)))));
  }

  private static byte[] validAllEraBlockBytes() throws Exception {
    try (InputStream in =
        BeanIndexProjectionAssemblyTest.class.getResourceAsStream(
            "/blocks/preview-alonzo-head.cbor")) {
      return in.readAllBytes();
    }
  }

  private static LedgerProjection projectionWithPoolAnchor() {
    LedgerProjection projection = new LedgerProjection();
    projection.apply(blockWithPoolAnchor());
    return projection;
  }

  private static IngestBlock blockWithPoolAnchor() {
    return blockWithPoolAnchor(Fixtures.point(100, 0xA1), 0x10, "https://pool.example/meta.json");
  }

  private static IngestBlock blockWithBlockedPoolAnchor(IndexPoint point, int txIdFill) {
    return blockWithPoolAnchor(point, txIdFill, "ftp://pool.example/meta.json");
  }

  private static IngestBlock blockWithPoolAnchor(IndexPoint point, int txIdFill, String url) {
    byte[] poolId = Fixtures.hash28(0x0B);
    byte[] vrf = Fixtures.hash32(0x0C);
    Cert.PoolRegister.MetadataRef ref =
        new Cert.PoolRegister.MetadataRef(url, Fixtures.hash32(0x0D));
    return new IngestBlock(
        point,
        1,
        List.of(
            Fixtures.btxStateEvents(
                Fixtures.txCerts(txIdFill, List.of(new Cert.PoolRegister(poolId, vrf, ref))))));
  }
}
