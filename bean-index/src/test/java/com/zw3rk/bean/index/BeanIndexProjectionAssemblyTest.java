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
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.dex.PoolState;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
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
  void rocksDbProjectionBundleRestorePreservesProjectionQuerySurfaces(@TempDir Path dir)
      throws Exception {
    Map<String, String> opts = Map.of("--backend", "rocksdb", "--rocksdb-dir", dir.toString());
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
        new Cert.PoolRegister.MetadataRef(
            "https://pool.example/meta.json", Fixtures.hash32(0x0D));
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
    Governance.Voter voter =
        new Governance.Voter(Governance.Role.DREP_KEY, Fixtures.hash28(0x44));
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
                Fixtures.btx(
                    Fixtures.txMint(
                        0x20,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(
                                holder, 2_000_000L, Fixtures.oneAsset(handleNft, 1))),
                        Fixtures.oneAsset(handleNft, 1)))));
    IngestBlock ledgerBlock =
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.txCerts(
                        0x30,
                        List.of(
                            poolRegistration,
                            new Cert.RegDRep(drep, 500L),
                            new Cert.DelegStaking(staker, new Cert.Delegatee.Stake(poolId))))),
                Fixtures.btx(govTx)));
    IngestBlock dexBlock = dexPoolBlock(300, 0xC3, 3, 0x40, "pool-a", 1_000_000L, 1000L);
    IngestBlock dexTradeBlock = dexPoolBlock(400, 0xD4, 4, 0x41, "pool-a", 1_100_000L, 900L);

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ChainEventBus bus = new ChainEventBus();
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, bus, backend.liveIndex(), "mainnet", ProjectionSeed.EMPTY);
      IndexIngestor ingestor = new IndexIngestor(backend.liveIndex(), bus);
      ingestor.ingest(new ChainEvent.RollForward(handleBlock));
      ingestor.ingest(new ChainEvent.RollForward(ledgerBlock));
      ingestor.ingest(new ChainEvent.RollForward(dexBlock));
      ingestor.ingest(new ChainEvent.RollForward(dexTradeBlock));
      BeanIndexMain.persistRuntimeProjections(opts, backend.liveIndex(), "mainnet", projections);
    }

    try (IndexBackend reopened = new RocksDbBackendFactory().open(opts)) {
      ProjectionBundleStore.Bundle restored = reopened.projections().bundle().orElseThrow();

      HandleIndex handles = new HandleIndex();
      handles.restore(restored.handles());
      assertArrayEquals(holder, handles.resolveAt("cardano", 400).orElseThrow());

      DexPoolTracker dexPools = new DexPoolTracker();
      dexPools.restore(restored.dexPools());
      PoolState pool = dexPools.latest(dexPoolId).orElseThrow();
      assertEquals(BigInteger.valueOf(1_100_000L), pool.reserveA());
      assertEquals(BigInteger.valueOf(900L), pool.reserveB());
      DexTradeTracker dexTrades = new DexTradeTracker();
      dexTrades.restore(restored.dexTrades());
      assertEquals(1, dexTrades.pairs().size());
      assertEquals(1, restored.dexTrades().byPair().values().iterator().next().tradeCount());

      LedgerProjection ledger = new LedgerProjection();
      ledger.restore(restored.ledger());
      assertEquals(poolMeta.url(), ledger.poolAnchors().get(HEX.formatHex(poolId)).url());
      assertEquals(1_000_000L, ledger.poolParams().get(HEX.formatHex(poolId)).pledge());
      assertArrayEquals(poolId, ledger.delegationOf(staker).orElseThrow());
      assertTrue(ledger.isRegisteredDRep(drep));
      assertEquals(1, ledger.tabledProposalCount());
      assertEquals(Governance.Vote.YES, ledger.governance().votesFor(actionId).get(voter));
      assertEquals(voteAnchor.url(), ledger.voteAnchors().values().iterator().next().url());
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
        rocks, "preview", immutable.toString(), abandoned.point(), emptyBundleAt(abandoned.point()));
    try (ImmutableDb db = new ImmutableDb(immutable)) {
      byte[] blockBytes = validAllEraBlockBytes();
      db.append(0, base.point().slot(), base.point().hash(), new byte[] {1}, blockBytes);
      db.append(
          1, abandoned.point().slot(), abandoned.point().hash(), new byte[] {1}, blockBytes);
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
        new IndexIngestor(backend.liveIndex(), bus).ingest(new ChainEvent.RollBackward(base.point()));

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
        List.of(Fixtures.btx(Fixtures.tx(txid, List.of(), List.of(out)))));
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
            Fixtures.btx(
                Fixtures.txCerts(txIdFill, List.of(new Cert.PoolRegister(poolId, vrf, ref))))));
  }
}
