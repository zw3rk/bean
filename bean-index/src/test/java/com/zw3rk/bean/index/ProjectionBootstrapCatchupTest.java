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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.backend.ProjectionBundleStore;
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
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The projection-only bootstrap catch-up ({@link ProjectionBootstrapCatchup}): fold ONLY the four
 * projections over a settled store from an old bundle tip {@code S} up to the index tip {@code T},
 * preserving the index. This is the RocksDB deep-recovery path taken when the persisted bundle has
 * fallen below the retained rollback window (plan Option A, Phase 1/3).
 *
 * <p>Synthetic ground truth (CLAUDE.md): a small $handle timeline whose caught-up state is
 * hand-known — a mint then three transfers. The old bundle is seeded at the second block, so the
 * catch-up must fold the remaining two and land the projections byte-for-byte on a from-genesis
 * fold of the whole chain (the oracle). The decoder is injected, so the store's block bytes are
 * irrelevant; each stored block maps to a known {@link IngestBlock}.
 */
final class ProjectionBootstrapCatchupTest {

  private static final byte[] POLICY = AdaHandle.mainnetPolicy();
  private static final AssetId CARDANO = new AssetId(POLICY, AdaHandle.classicAssetName("cardano"));
  private static final byte[] ADDR_A = Fixtures.baseAddress(0x01, 0x02);
  private static final byte[] ADDR_B = Fixtures.baseAddress(0x03, 0x04);
  private static final byte[] ADDR_C = Fixtures.baseAddress(0x05, 0x06);
  private static final byte[] ADDR_D = Fixtures.baseAddress(0x07, 0x08);

  private static final DexRegistry REGISTRY = DexRegistry.forNetwork("preview");

  @TempDir Path dir;

  /** The four-block $cardano timeline; block number = index into the chain (for the decoder). */
  private static List<IngestBlock> chain() {
    return List.of(
        mint(100, 0xA1, 0, 0x10, ADDR_A), // block 0: mint $cardano → A
        move(200, 0xB2, 1, 0x11, ADDR_B), // block 1: → B   (S, the old bundle tip)
        move(300, 0xC3, 2, 0x12, ADDR_C), // block 2: → C
        move(400, 0xD4, 3, 0x13, ADDR_D)); // block 3: → D  (T, the index tip)
  }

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

  /** Append the chain to a settled store; the injected decoder maps each stored block by number. */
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

  /** Fold {@code blocks} into a fresh set of trackers and snapshot them into a bundle. */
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

  /** Assert two handle snapshots carry the same $cardano move timeline (byte-exact). */
  private static void assertSameCardanoTimeline(
      HandleIndex.Snapshot expected, HandleIndex.Snapshot actual) {
    List<HandleIndex.Move> want = expected.history().get("cardano");
    List<HandleIndex.Move> got = actual.history().get("cardano");
    assertEquals(want.size(), got.size(), "same number of $cardano moves");
    for (int i = 0; i < want.size(); i++) {
      assertEquals(want.get(i).slot(), got.get(i).slot(), "move " + i + " slot");
      assertArrayEquals(want.get(i).address(), got.get(i).address(), "move " + i + " address");
    }
  }

  // ---- positive: catch up to the index tip, matching a from-genesis fold ----------------------

  @Test
  void foldsProjectionsFromStaleBundleTipUpToIndexTip() {
    List<IngestBlock> chain = chain();
    IndexPoint manifestTip = chain.get(1).point(); // S — the old (stale) bundle tip
    IndexPoint indexTip = chain.get(3).point(); // T — the persisted index tip

    ProjectionBundleStore.Bundle seed = foldBundle(chain.subList(0, 2)); // bundle at S
    assertEquals(manifestTip, seed.tip(), "pre-condition: seed bundle is at S");
    assertEquals(2, seed.handles().history().get("cardano").size(), "seed has moves A,B");

    try (ImmutableDb db = storeOf(dir.resolve("imm.dat"), chain)) {
      ProjectionBootstrapCatchup.Result result =
          ProjectionBootstrapCatchup.run(
              db,
              seed,
              decoderFor(chain),
              indexTip,
              manifestTip,
              REGISTRY,
              null,
              InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
              DexTransactionContextTradeDecoders.none());

      assertEquals(2L, result.folded(), "the two post-S settled blocks were folded");
      assertTrue(result.bundle().isPresent(), "coverage reached T → a fresh bundle");
      ProjectionBundleStore.Bundle caughtUp = result.bundle().orElseThrow();
      assertEquals(indexTip, caughtUp.tip(), "the fresh bundle sits at the index tip T");

      // Ground truth: the caught-up projections equal a from-genesis fold of the whole chain.
      ProjectionBundleStore.Bundle oracle = foldBundle(chain);
      assertSameCardanoTimeline(oracle.handles(), caughtUp.handles());
      assertEquals(4, caughtUp.handles().history().get("cardano").size(), "all four moves present");
      assertArrayEquals(
          ADDR_D,
          caughtUp.handles().history().get("cardano").get(3).address(),
          "the last folded move handed $cardano to D");
    }
  }

  // ---- negative: settled store does not cover the gap ⇒ coverage failure ----------------------

  @Test
  void returnsEmptyWhenSettledStoreDoesNotReachIndexTip() {
    List<IngestBlock> chain = chain();
    IndexPoint manifestTip = chain.get(1).point();
    IndexPoint indexTip = chain.get(3).point();
    ProjectionBundleStore.Bundle seed = foldBundle(chain.subList(0, 2));

    // The store holds only blocks 0..2 (tip at slot 300) — short of the index tip T at slot 400.
    try (ImmutableDb db = storeOf(dir.resolve("imm-short.dat"), chain.subList(0, 3))) {
      ProjectionBootstrapCatchup.Result result =
          ProjectionBootstrapCatchup.run(
              db,
              seed,
              decoderFor(chain),
              indexTip,
              manifestTip,
              REGISTRY,
              null,
              InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH,
              DexTransactionContextTradeDecoders.none());

      assertTrue(
          result.bundle().isEmpty(), "the store cannot reach T ⇒ coverage failure, no bundle");
    }
  }
}
