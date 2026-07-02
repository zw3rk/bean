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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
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

  private static final ImmutableDbBackfill.BlockDecoder STUB_DECODER =
      sb ->
          Optional.of(
              new IngestBlock(new IndexPoint(sb.slotNo(), sb.hash()), sb.blockNo(), List.of()));

  @Test
  void restoredProjectionBundleSubscribesToLiveFollowAndRollback() throws Exception {
    IndexPoint base = Fixtures.point(100, 0xA1);
    ProjectionSeed seed = new ProjectionSeed(true, List.of(), Optional.of(emptyBundleAt(base)));
    ChainEventBus bus = new ChainEventBus();

    BeanIndexMain.RuntimeProjections projections =
        BeanIndexMain.assembleRuntimeProjections(
            Map.of("--backend", "lsm"), bus, new InMemoryIndex(), "preview", seed);

    assertEquals(
        7,
        bus.subscriberCount(),
        "handle, DEX pool, DEX trade, ledger, accounting, governance-tracker, withdrawal-tracker"
            + " subscribers");
    assertTips(base, projections);

    IndexPoint live = Fixtures.point(200, 0xB2);
    bus.publish(new ChainEvent.RollForward(new IngestBlock(live, 2, List.of())));
    assertTips(live, projections);

    bus.publish(new ChainEvent.RollBackward(base));
    assertTips(base, projections);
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
    RocksDbBackendFactory.writeProjectionBundle(rocks, "preview", immutable.toString(), base, stale);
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
        new IndexIngestor(backend.liveIndex(), bus).ingest(new ChainEvent.RollBackward(base.point()));

        assertFalse(projections.projectionApisReady());
      }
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

  private static void assertTips(
      IndexPoint expected, BeanIndexMain.RuntimeProjections projections) {
    assertEquals(expected, projections.handleIndex().tip().orElseThrow());
    assertEquals(expected, projections.dexPools().tip().orElseThrow());
    assertEquals(expected, projections.dexTrades().tip().orElseThrow());
    assertEquals(expected, projections.ledgerProjection().tip().orElseThrow());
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
            GovState.EMPTY));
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
            Fixtures.btx(
                Fixtures.txCerts(txIdFill, List.of(new Cert.PoolRegister(poolId, vrf, ref))))));
  }
}
