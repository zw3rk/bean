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
package com.zw3rk.bean.index.backend;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.RocksDbIndex;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RocksDbBackendFactoryTest {

  private static final IndexPoint A = Fixtures.point(100, 0xA1);
  private static final IndexPoint B = Fixtures.point(200, 0xB2);
  private static final IndexPoint C = Fixtures.point(300, 0xC3);
  private static final IndexPoint D = Fixtures.point(400, 0xD4);
  private static final IndexPoint E = Fixtures.point(500, 0xE5);

  @Test
  void emptyRocksDbCanOpenWithoutProjectionBundle(@TempDir Path dir) throws Exception {
    try (IndexBackend backend =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString()))) {
      assertEquals("rocksdb", backend.capabilities().name());
      assertTrue(backend.projections().bundle().isEmpty());
      assertTrue(backend.liveIndex().tip().isEmpty());
    }
  }

  @Test
  void nonEmptyRocksDbRejectsMissingProjectionBundleUnlessOverrideIsSet(@TempDir Path dir)
      throws Exception {
    buildRocksDbBase(dir);

    assertThrows(
        IllegalStateException.class,
        () -> new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString())));

    try (IndexBackend backend =
        new RocksDbBackendFactory()
            .open(Map.of("--rocksdb-dir", dir.toString(), "--allow-missing-projections", ""))) {
      assertEquals("rocksdb", backend.capabilities().name());
      assertTrue(backend.projections().bundle().isEmpty());
      assertEquals(Fixtures.point(100, 0xA1), backend.settledTip().orElseThrow());
    }
  }

  @Test
  void opensProjectionBundleWhoseTipMatchesRocksDbTip(@TempDir Path dir) throws Exception {
    buildRocksDbBase(dir);
    ProjectionBundleStore.Bundle bundle = ProjectionBundleStoreTest.bundle();
    List<ProjectionSnapshot> snapshots =
        RocksDbBackendFactory.writeProjectionBundle(
            dir, "preview", "/immutable", Fixtures.point(100, 0xA1), bundle);

    try (IndexBackend backend =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString()))) {
      assertTrue(backend.projections().complete());
      assertEquals(snapshots, backend.projections().snapshots());
      assertEquals(bundle.tip(), backend.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void rejectsProjectionManifestTipMismatch(@TempDir Path dir) throws Exception {
    buildRocksDbBase(dir);
    RocksDbBackendFactory.writeProjectionBundle(
        dir,
        "preview",
        "/immutable",
        Fixtures.point(100, 0xA1),
        ProjectionBundleStoreTest.bundle());
    Path manifest =
        dir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR)
            .resolve(RocksDbBackendFactory.PROJECTIONS_MANIFEST);
    String text = Files.readString(manifest).replace("tipSlot=100", "tipSlot=200");
    Files.writeString(manifest, text);

    assertThrows(
        IllegalStateException.class,
        () -> new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString())));
  }

  @Test
  void reconcilesIndexAheadOfLaggingBundleWithinRollbackWindow(@TempDir Path dir) throws Exception {
    // Index tip C is AHEAD of the persisted bundle tip A by two blocks, both within the rollback
    // window — the normal unclean-shutdown lag. The reopen must roll the index back to A and
    // restore, not crash-loop on a strict tip-equality check.
    applyChain(RocksDbIndex.open(dir), A, B, C);
    RocksDbBackendFactory.writeProjectionBundle(dir, "preview", "/immutable", A, bundleAt(A));

    try (IndexBackend backend =
        new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString()))) {
      assertEquals(A, backend.liveIndex().tip().orElseThrow(), "index rolled back to bundle tip");
      assertTrue(backend.projections().complete(), "bundle restored");
      assertEquals(A, backend.projections().bundle().orElseThrow().tip());
      assertArrayEquals(
          Fixtures.baseAddress(0x01, 0x02),
          backend
              .projections()
              .bundle()
              .orElseThrow()
              .handles()
              .history()
              .get("cardano")
              .get(0)
              .address(),
          "restored projection state matches the bundle");
    }
  }

  @Test
  void resetsAndSeedsEmptyWhenBundleOlderThanRollbackWindow(@TempDir Path dir) throws Exception {
    // Bundle tip A predates the retained rollback window (depth 3, five blocks applied so only
    // C/D/E are journaled). The reopen cannot roll back to A; it must self-heal (reset the index +
    // seed EMPTY so projections re-fold) rather than crash.
    try (RocksDbIndex index = RocksDbIndex.open(dir, 3)) {
      for (IndexPoint point : List.of(A, B, C, D, E)) {
        index.apply(new IngestBlock(point, point.slot(), List.of()));
      }
    }
    RocksDbBackendFactory.writeProjectionBundle(dir, "preview", "/immutable", A, bundleAt(A));

    try (IndexBackend backend =
        new RocksDbBackendFactory()
            .open(Map.of("--rocksdb-dir", dir.toString(), "--rocksdb-max-rollback-depth", "3"))) {
      assertTrue(backend.liveIndex().tip().isEmpty(), "index reset to empty for a fresh re-fold");
      assertTrue(backend.projections().bundle().isEmpty(), "projections seed EMPTY (re-fold)");
      assertFalse(backend.projections().complete());
    }
  }

  @Test
  void degradesWhenBundleOlderThanWindowAndAllowMissingSet(@TempDir Path dir) throws Exception {
    // With --allow-missing-projections the deep-gap case keeps a valid index for Tier-1 serving
    // (rolled back only as far as the retained window while trying to reach the bundle) rather than
    // resetting it to empty. Projections degrade to EMPTY.
    try (RocksDbIndex index = RocksDbIndex.open(dir, 3)) {
      for (IndexPoint point : List.of(A, B, C, D, E)) {
        index.apply(new IngestBlock(point, point.slot(), List.of()));
      }
    }
    RocksDbBackendFactory.writeProjectionBundle(dir, "preview", "/immutable", A, bundleAt(A));

    try (IndexBackend backend =
        new RocksDbBackendFactory()
            .open(
                Map.of(
                    "--rocksdb-dir", dir.toString(),
                    "--rocksdb-max-rollback-depth", "3",
                    "--allow-missing-projections", ""))) {
      IndexPoint tip = backend.liveIndex().tip().orElseThrow();
      assertTrue(tip.slot() < E.slot(), "index rolled back toward the bundle, kept for Tier-1");
      assertTrue(tip.slot() > A.slot(), "but not reset to empty — a valid earlier tip remains");
      assertTrue(backend.projections().bundle().isEmpty());
    }
  }

  @Test
  void fallsBackToResetWhenImmutableDbDoesNotCoverGap(@TempDir Path dir) throws Exception {
    // Bundle tip A predates the rollback window (depth 3, five blocks applied). A settled store is
    // present but only reaches C — it does NOT cover (A, E], so the projection-only catch-up cannot
    // reach the index tip. The reopen must fall back cleanly to the reset+re-fold path, not crash.
    try (RocksDbIndex index = RocksDbIndex.open(dir, 3)) {
      for (IndexPoint point : List.of(A, B, C, D, E)) {
        index.apply(new IngestBlock(point, point.slot(), List.of()));
      }
    }
    RocksDbBackendFactory.writeProjectionBundle(dir, "preview", "/immutable", A, bundleAt(A));
    Path immutable = dir.resolve("imm-short.dat");
    try (ImmutableDb db = storeOf(immutable, A, B, C)) {
      // store holds A,B,C only (tip slot 300) — short of the index tip E (slot 500)
    }

    try (IndexBackend backend =
        new RocksDbBackendFactory()
            .open(
                Map.of(
                    "--rocksdb-dir", dir.toString(),
                    "--rocksdb-max-rollback-depth", "3",
                    "--immutabledb", immutable.toString()))) {
      assertTrue(backend.liveIndex().tip().isEmpty(), "no coverage ⇒ reset to empty for a re-fold");
      assertTrue(backend.projections().bundle().isEmpty(), "projections seed EMPTY (re-fold)");
      assertFalse(backend.projections().complete());
    }
  }

  @Test
  void inWindowBundleUsesRollbackEvenWithImmutableDbPresent(@TempDir Path dir) throws Exception {
    // A lagging-but-in-window bundle must still take the cheap roll-back fast path, NOT the
    // projection-only catch-up, even when a covering --immutabledb is available.
    applyChain(RocksDbIndex.open(dir), A, B, C);
    RocksDbBackendFactory.writeProjectionBundle(dir, "preview", "/immutable", A, bundleAt(A));
    Path immutable = dir.resolve("imm.dat");
    try (ImmutableDb db = storeOf(immutable, A, B, C)) {
      // covers (A, C]; must be ignored because the in-window roll-back is preferred
    }

    try (IndexBackend backend =
        new RocksDbBackendFactory()
            .open(
                Map.of("--rocksdb-dir", dir.toString(), "--immutabledb", immutable.toString()),
                failingDecoder())) {
      assertEquals(A, backend.liveIndex().tip().orElseThrow(), "index rolled back to bundle tip A");
      assertTrue(backend.projections().complete(), "in-window bundle restored via cheap roll-back");
      assertEquals(A, backend.projections().bundle().orElseThrow().tip());
    }
  }

  @Test
  void rejectsBundleAheadOfIndex(@TempDir Path dir) throws Exception {
    // A bundle tip newer than the index tip is genuinely inconsistent (the index drives the
    // bundle), so it must be refused rather than reconciled.
    applyChain(RocksDbIndex.open(dir), A);
    RocksDbBackendFactory.writeProjectionBundle(dir, "preview", "/immutable", B, bundleAt(B));

    assertThrows(
        IllegalStateException.class,
        () -> new RocksDbBackendFactory().open(Map.of("--rocksdb-dir", dir.toString())));
  }

  private static void buildRocksDbBase(Path dir) throws Exception {
    applyChain(RocksDbIndex.open(dir), A);
  }

  /** Append empty-block placeholders (contiguous block numbers) to a settled store. */
  private static ImmutableDb storeOf(Path file, IndexPoint... points) {
    ImmutableDb db = new ImmutableDb(file);
    long blockNo = 0;
    for (IndexPoint point : points) {
      db.append(blockNo++, point.slot(), point.hash(), new byte[] {1}, new byte[] {2});
    }
    return db;
  }

  /** A decoder that must never be invoked (asserts the catch-up fold did not run). */
  private static ImmutableDbBackfill.BlockDecoder failingDecoder() {
    return sb -> {
      throw new AssertionError("projection catch-up fold ran on the in-window fast path");
    };
  }

  /** Apply a chain of empty blocks to {@code index}, then close it (persisting the tip). */
  private static void applyChain(RocksDbIndex index, IndexPoint... points) throws Exception {
    try (index) {
      long blockNo = 1;
      for (IndexPoint point : points) {
        index.apply(new IngestBlock(point, blockNo++, List.of()));
      }
    }
  }

  /** A minimal projection bundle pinned to {@code tip}, with one observable handle move. */
  static ProjectionBundleStore.Bundle bundleAt(IndexPoint tip) {
    HandleIndex.Snapshot handles =
        new HandleIndex.Snapshot(
            List.of(),
            tip,
            Map.of(
                "cardano",
                List.of(new HandleIndex.Move(Fixtures.baseAddress(0x01, 0x02), tip.slot()))));
    DexPoolTracker.Snapshot dexPools = new DexPoolTracker.Snapshot(tip, Map.of());
    DexTradeTracker.Snapshot dexTrades =
        new DexTradeTracker.Snapshot(tip, Map.of(), Map.of(), Map.of());
    LedgerProjection.Snapshot ledger =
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
            GovState.seeded(Map.of(), Map.of()));
    return new ProjectionBundleStore.Bundle(handles, dexPools, dexTrades, ledger);
  }
}
