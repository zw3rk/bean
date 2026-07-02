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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.RocksDbIndex;
import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.ProjectionBundleStore;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexRegistry;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.dex.DexTransactionContextTradeDecoders;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression: a RocksDB backend whose persisted projection bundle has fallen <b>below the retained
 * rollback window</b> must recover CHEAPLY — re-folding only the projections over the settled store
 * — instead of discarding the whole persisted index and re-folding it from genesis.
 *
 * <p>The bug: the deep-gap reconcile (bundle older than the rollback window) always called {@code
 * RocksDbIndex.resetToEmpty()} + seeded {@code ProjectionSeed.EMPTY}, so on a long-uptime unclean
 * shutdown the entire persisted index was thrown away and re-folded from genesis (expensive). A
 * co-located {@code --immutabledb} already holds those blocks, so the projections can be caught up
 * over it while the index is preserved at its tip.
 *
 * <p>The fix (plan {@code configurable-backend-rocksdb-projection-persistence.md} §3 Option A,
 * Phase 1/3): keep the index at its tip {@code T} and re-fold ONLY the four projections from the
 * stale bundle tip {@code S} to {@code T} over the ImmutableDB ({@code
 * ProjectionBootstrapCatchup}), then repair the on-disk bundle to {@code T} so the next reopen is a
 * no-op reconcile.
 */
final class Regression_rocksdb_projection_bundle_stale_catchup {

  private static final byte[] POLICY = AdaHandle.mainnetPolicy();
  private static final AssetId CARDANO = new AssetId(POLICY, AdaHandle.classicAssetName("cardano"));
  private static final byte[] ADDR_A = Fixtures.baseAddress(0x01, 0x02);
  private static final byte[] ADDR_B = Fixtures.baseAddress(0x03, 0x04);
  private static final byte[] ADDR_C = Fixtures.baseAddress(0x05, 0x06);
  private static final byte[] ADDR_D = Fixtures.baseAddress(0x07, 0x08);
  private static final DexRegistry REGISTRY = DexRegistry.forNetwork("preview");

  /** A four-block $cardano timeline; block number = index into the chain (for the decoder). */
  private static List<IngestBlock> chain() {
    return List.of(
        mint(100, 0xA1, 0, 0x10, ADDR_A), // block 0: mint $cardano → A   (S, the stale bundle tip)
        move(200, 0xB2, 1, 0x11, ADDR_B), // block 1: → B
        move(300, 0xC3, 2, 0x12, ADDR_C), // block 2: → C
        move(400, 0xD4, 3, 0x13, ADDR_D)); // block 3: → D  (T, the persisted index tip)
  }

  @Test
  void deepGapCatchesUpProjectionsAndPreservesTheIndex(@TempDir Path dir) throws Exception {
    List<IngestBlock> chain = chain();
    IndexPoint manifestTip = chain.get(0).point(); // S
    IndexPoint indexTip = chain.get(3).point(); // T
    ImmutableDbBackfill.BlockDecoder decoder = decoderFor(chain);

    // Persist a RocksDB index to T with a shallow rollback window (depth 2): only blocks 2 and 3
    // are
    // journaled, so the bundle tip S (block 0) predates the retained window — the deep-gap case.
    try (RocksDbIndex index = RocksDbIndex.open(dir, 2)) {
      for (IngestBlock b : chain) {
        index.apply(b);
      }
      assertEquals(indexTip, index.tip().orElseThrow(), "pre-condition: index persisted at T");
      // Confirm the gap really is below the window (else this would be the cheap in-window path).
      assertTrue(index.canRollbackTo(chain.get(1).point()), "block 1 is inside the depth-2 window");
      assertTrue(!index.canRollbackTo(manifestTip), "S (block 0) predates the window — deep gap");
    }
    // The last checkpoint only made it to S — the stale bundle a long-uptime unclean shutdown left.
    RocksDbBackendFactory.writeProjectionBundle(
        dir, "preview", "/immutable", manifestTip, foldBundle(chain.subList(0, 1)));

    // A co-located settled store holds the whole chain (covers the gap (S, T]).
    Path immutable = dir.resolve("imm.dat");
    try (ImmutableDb db = storeOf(immutable, chain)) {
      // no-op: closed below; opened again by the backend under --immutabledb
    }

    Map<String, String> opts =
        Map.of(
            "--rocksdb-dir",
            dir.toString(),
            "--rocksdb-max-rollback-depth",
            "2",
            "--immutabledb",
            immutable.toString(),
            "--network",
            "preview");

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts, decoder)) {
      assertEquals(
          indexTip, backend.liveIndex().tip().orElseThrow(), "index PRESERVED at T (not reset)");
      assertTrue(backend.projections().complete(), "projections caught up (not empty/degraded)");
      ProjectionBundleStore.Bundle bundle = backend.projections().bundle().orElseThrow();
      assertEquals(indexTip, bundle.tip(), "the caught-up bundle sits at T");

      // Ground truth: the caught-up projections equal a from-genesis fold of the whole chain.
      List<HandleIndex.Move> moves = bundle.handles().history().get("cardano");
      assertEquals(4, moves.size(), "all four $cardano moves folded (S seed + the (S,T] tail)");
      assertArrayEquals(
          ADDR_D, moves.get(3).address(), "the last folded move handed $cardano to D");
    }

    // The catch-up repaired the on-disk bundle to T: reopening WITHOUT --immutabledb is now a no-op
    // reconcile (index and bundle both at T) — the deep-gap re-fold is paid once.
    try (IndexBackend reopened =
        new RocksDbBackendFactory()
            .open(Map.of("--rocksdb-dir", dir.toString(), "--rocksdb-max-rollback-depth", "2"))) {
      assertEquals(indexTip, reopened.liveIndex().tip().orElseThrow(), "index still at T");
      assertTrue(reopened.projections().complete(), "bundle now matches the index — no re-fold");
      assertEquals(indexTip, reopened.projections().bundle().orElseThrow().tip(), "bundle at T");
    }
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static IngestBlock mint(long slot, int hashFill, long blockNo, int txid, byte[] addr) {
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    txid,
                    List.of(),
                    List.of(Fixtures.assetOut(addr, 2_000_000L, Fixtures.oneAsset(CARDANO, 1))),
                    Fixtures.oneAsset(CARDANO, 1)))));
  }

  private static IngestBlock move(long slot, int hashFill, long blockNo, int txid, byte[] addr) {
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        blockNo,
        List.of(
            Fixtures.btx(
                Fixtures.tx(
                    txid,
                    List.of(),
                    List.of(Fixtures.assetOut(addr, 2_000_000L, Fixtures.oneAsset(CARDANO, 1)))))));
  }

  private static ImmutableDb storeOf(Path file, List<IngestBlock> chain) {
    ImmutableDb db = new ImmutableDb(file);
    for (IngestBlock b : chain) {
      db.append(b.blockNo(), b.point().slot(), b.point().hash(), new byte[] {1}, new byte[] {2});
    }
    return db;
  }

  private static ImmutableDbBackfill.BlockDecoder decoderFor(List<IngestBlock> chain) {
    return sb -> Optional.of(chain.get((int) sb.blockNo()));
  }

  /** Fold {@code blocks} into fresh trackers and snapshot them into a policy-consistent bundle. */
  private static ProjectionBundleStore.Bundle foldBundle(List<IngestBlock> blocks) {
    HandleIndex handles = new HandleIndex();
    DexPoolTracker dexPools =
        new DexPoolTracker(REGISTRY, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, null);
    DexTradeTracker dexTrades =
        new DexTradeTracker(
            REGISTRY,
            InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
            null,
            DexTransactionContextTradeDecoders.none());
    LedgerProjection ledger = new LedgerProjection();
    for (IngestBlock b : blocks) {
      handles.apply(b);
      dexPools.apply(b);
      dexTrades.apply(b);
      ledger.apply(b);
    }
    return new ProjectionBundleStore.Bundle(
        handles.snapshot(), dexPools.snapshot(), dexTrades.snapshot(), ledger.snapshot());
  }
}
