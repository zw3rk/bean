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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The accounting-checkpoint restore decision in {@code BeanIndexMain.wireAccountingProjection}
 * (task&nbsp;#52), pinned through the public wiring seam {@link
 * BeanIndexMain#assembleRuntimeProjections}. Complements {@code
 * Regression_task52_accounting_checkpoint_lag_catchup} (the lagging-within-epoch restore +
 * catch-up) with:
 *
 * <ul>
 *   <li><b>Positive</b> — checkpoint tip == index tip → restore at the tip, <em>no</em> catch-up
 *       (the unchanged happy path).
 *   <li><b>Negative</b> — checkpoint tip &gt; index tip, a boundary-crossing lagging gap, or a
 *       corrupt/unreadable checkpoint → clean fall back to the genesis seed + re-fold, no crash.
 * </ul>
 *
 * <p>(The remaining positive — no checkpoint → genesis seed + catch-up from origin — is pinned by
 * {@code Regression_rocksdb_genesis_accounting_catchup}.)
 */
final class AccountingCheckpointRestoreWiringTest {

  private static final byte[] POOL_A = filled(28, 0xAA);

  private static final String SHELLEY_JSON =
      """
      {
        "maxLovelaceSupply": 45000000000000000,
        "epochLength": 86400,
        "activeSlotsCoeff": 0.05,
        "protocolParams": {
          "rho": 0.003, "tau": 0.20, "a0": 0.3, "nOpt": 150, "decentralisationParam": 1
        }
      }
      """;
  private static final String BYRON_JSON =
      """
      { "nonAvvmBalances": { "FUNDED": "30000000000000000" }, "avvmDistr": {} }
      """;

  @TempDir Path dir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  private static ConwayBlockBody.BlockTransaction btx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, new byte[0], new WitnessSet(List.of()), new byte[0], null, true);
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo, Transaction... txs) {
    List<ConwayBlockBody.BlockTransaction> bts =
        Arrays.stream(txs).map(AccountingCheckpointRestoreWiringTest::btx).toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 6, 0, POOL_A);
  }

  private Map<String, String> opts(Path rocksDir) throws Exception {
    Path shelley = Files.writeString(dir.resolve("shelley-genesis.json"), SHELLEY_JSON);
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    return Map.of(
        "--backend", "rocksdb",
        "--rocksdb-dir", rocksDir.toString(),
        "--shelley-genesis", shelley.toString(),
        "--byron-genesis", byron.toString());
  }

  private BeanIndexMain.RuntimeProjections wire(Map<String, String> opts, IndexBackend backend)
      throws Exception {
    return BeanIndexMain.assembleRuntimeProjections(
        opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());
  }

  // block0 @ 10 (epoch 0), block1 @ 90000 (epoch 1), block2 @ 95000 (epoch 1).
  private final IngestBlock block0 =
      block(10, 0xA1, 0, produce(0xA1, 0x11, 100L), produce(0xA2, 0x22, 200L));
  private final IngestBlock block1 = block(90_000, 0xB1, 1);
  private final IngestBlock block2 = block(95_000, 0xC1, 2);

  /** Positive: checkpoint tip == index tip → restore, re-derive incremental stake, NO catch-up. */
  @Test
  void checkpointAtTheIndexTipRestoresWithNoCatchUp() throws Exception {
    List<IngestBlock> chain = List.of(block0, block1);
    Path rocksDir = dir.resolve("rocksdb");
    Path projDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts = opts(rocksDir);

    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      for (IngestBlock b : chain) {
        db.append(b.blockNo(), b.point().slot(), b.point().hash(), new byte[] {1}, new byte[] {2});
      }
      ImmutableDbBackfill.BlockDecoder decoder = sb -> Optional.of(chain.get((int) sb.blockNo()));
      IndexIngestor ingestor = new IndexIngestor(backend.liveIndex());
      chain.forEach(ingestor::ingestBackfill);
      ingestor.finishBackfill();

      // Prior run: checkpoint accounting at block1 == the index tip.
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), wire(opts, backend), decoder);
      assertEquals(block1.point(), AccountingCheckpointStore.read(projDir).orElseThrow().tip());

      // Restart with the index STILL at block1: exact match ⇒ restore, no catch-up.
      BeanIndexMain.RuntimeProjections restart = wire(opts, backend);
      assertEquals(
          1L,
          restart.accounting().currentEpoch(),
          "restored at the checkpoint epoch (not genesis)");
      assertFalse(restart.accountingCatchup().needed(), "no catch-up when checkpoint == index tip");
      assertTrue(
          restart.accounting().tip().isEmpty(),
          "the exact-match restore does not position a tip (it already sits at the index tip)");
      assertEquals(
          100L,
          restart.accounting().utxoStakeOf(Credential.keyHash(filled(28, 0x11))),
          "incremental stake re-derived from the index at restore");
    }
  }

  /** Negative: checkpoint tip &gt; index tip (ahead) → ignore it, fall back to the genesis seed. */
  @Test
  void checkpointAheadOfTheIndexFallsBackToGenesis() throws Exception {
    Path rocksDir = dir.resolve("rocksdb");
    Path projDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts = opts(rocksDir);

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      // Index persisted only at block1, but a checkpoint written AHEAD at block2 (a stale/corrupt
      // state, e.g. an index rolled back below the checkpoint): unusable.
      IndexIngestor ingestor = new IndexIngestor(backend.liveIndex());
      ingestor.ingestBackfill(block0);
      ingestor.ingestBackfill(block1);
      ingestor.finishBackfill();

      LedgerState ahead = new LedgerState();
      StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
      ahead.seedSnapshots(empty, empty, empty, 1L);
      ahead.seedPots(new Pots(1L, 2L, 0L));
      AccountingCheckpointStore.write(projDir, block2.point(), ahead.snapshot());

      BeanIndexMain.RuntimeProjections restart = wire(opts, backend);
      assertEquals(
          0L,
          restart.accounting().currentEpoch(),
          "checkpoint ahead of the index is ignored → genesis seed (epoch 0)");
      assertTrue(restart.accountingCatchup().needed(), "genesis catch-up is planned");
      assertNull(
          restart.accountingCatchup().resumeAfter(), "genesis re-fold (resumeAfter == null)");
      assertFalse(restart.accountingCatchup().rebuildIncrementalStake());
    }
  }

  /**
   * Task&nbsp;#73: a lagging COMPLETE from-genesis checkpoint whose gap crosses an epoch boundary
   * is RESTORED and only the settled delta is folded — the checkpoint carries the incremental
   * stake, so every σ mark the delta freezes is correct, and there is <b>no</b> genesis re-fold.
   * (Before #73 this fell back to a full genesis re-fold — the ~65-min mainnet restart bug.)
   */
  @Test
  void laggingCompleteCheckpointCrossingAnEpochBoundaryFoldsOnlyTheDelta() throws Exception {
    IngestBlock block2b = block(180_000, 0xC2, 2); // epoch 2 (> the checkpoint's epoch 1)
    List<IngestBlock> chain = List.of(block0, block1, block2b);
    Path rocksDir = dir.resolve("rocksdb");
    Path projDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts = opts(rocksDir);

    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      for (IngestBlock b : chain) {
        db.append(b.blockNo(), b.point().slot(), b.point().hash(), new byte[] {1}, new byte[] {2});
      }
      ImmutableDbBackfill.BlockDecoder decoder = sb -> Optional.of(chain.get((int) sb.blockNo()));
      IndexIngestor ingestor = new IndexIngestor(backend.liveIndex());

      // Prior run: a from-genesis fold writes a COMPLETE checkpoint at block1 (epoch 1).
      ingestor.ingestBackfill(block0);
      ingestor.ingestBackfill(block1);
      ingestor.finishBackfill();
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), wire(opts, backend), decoder);
      AccountingCheckpointStore.Loaded cp = AccountingCheckpointStore.read(projDir).orElseThrow();
      assertEquals(block1.point(), cp.tip());
      assertTrue(cp.hasCompleteStake(), "the from-genesis checkpoint carries the complete stake");

      // Index advances into epoch 2 — the gap (block1, block2b] crosses the 1→2 boundary.
      ingestor.ingestBackfill(block2b);
      ingestor.finishBackfill();

      BeanIndexMain.RuntimeProjections restart = wire(opts, backend);
      assertEquals(
          1L,
          restart.accounting().currentEpoch(),
          "restored at the checkpoint epoch 1 — NOT re-seeded from genesis (task #73)");
      assertTrue(restart.accountingCatchup().needed(), "a delta catch-up is planned");
      assertEquals(
          block1.point(),
          restart.accountingCatchup().resumeAfter(),
          "the delta folds from the checkpoint tip (NOT genesis / resumeAfter != null)");
      assertFalse(
          restart.accountingCatchup().rebuildIncrementalStake(),
          "the restored stake is authoritative — not re-derived");
      assertTrue(
          restart.accountingCatchup().captureCompleteStake(),
          "the delta re-checkpoints the full state at the new index tip");
    }
  }

  /**
   * Negative: a lagging INCOMPLETE (v1 / snapshot-style) checkpoint whose gap crosses a boundary
   * still falls back to the genesis seed — its incremental stake cannot be re-derived at the
   * checkpoint tip, so a σ mark frozen mid-gap would be wrong. Only a COMPLETE checkpoint may
   * cross.
   */
  @Test
  void laggingIncompleteCheckpointCrossingAnEpochBoundaryFallsBackToGenesis() throws Exception {
    IngestBlock block2b = block(180_000, 0xC2, 2); // epoch 2 (> the checkpoint's epoch 1)
    Path rocksDir = dir.resolve("rocksdb");
    Path projDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts = opts(rocksDir);

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      IndexIngestor ingestor = new IndexIngestor(backend.liveIndex());
      ingestor.ingestBackfill(block0);
      ingestor.ingestBackfill(block1);
      ingestor.ingestBackfill(block2b);
      ingestor.finishBackfill();

      // A σ/pots-only (v1) checkpoint at block1 (epoch 1) — no complete incremental stake.
      LedgerState v1 = new LedgerState();
      StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
      v1.seedSnapshots(empty, empty, empty, 1L);
      v1.seedPots(new Pots(1L, 2L, 0L));
      AccountingCheckpointStore.write(projDir, block1.point(), v1.snapshot());

      BeanIndexMain.RuntimeProjections restart = wire(opts, backend);
      assertEquals(
          0L,
          restart.accounting().currentEpoch(),
          "an incomplete boundary-crossing checkpoint is ignored → genesis seed (epoch 0)");
      assertTrue(restart.accountingCatchup().needed());
      assertNull(
          restart.accountingCatchup().resumeAfter(), "genesis re-fold (resumeAfter == null)");
      assertFalse(restart.accountingCatchup().rebuildIncrementalStake());
    }
  }

  /**
   * Task&nbsp;#73 edge case (c): a COMPLETE checkpoint AHEAD of the index (the persisted index
   * rolled back / was rebuilt below it) REALIGNS — it restores the full state at the checkpoint tip
   * and lets the backfill skip the re-delivered settled blocks — rather than resetting to genesis.
   */
  @Test
  void completeCheckpointAheadOfTheIndexRealignsInsteadOfResetting() throws Exception {
    List<IngestBlock> chain = List.of(block0, block1, block2);
    Path rocksDir = dir.resolve("rocksdb");
    Path projDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts = opts(rocksDir);

    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      for (IngestBlock b : chain) {
        db.append(b.blockNo(), b.point().slot(), b.point().hash(), new byte[] {1}, new byte[] {2});
      }
      ImmutableDbBackfill.BlockDecoder decoder = sb -> Optional.of(chain.get((int) sb.blockNo()));

      // A from-genesis fold to block2 writes a COMPLETE checkpoint there…
      IndexIngestor full = new IndexIngestor(backend.liveIndex());
      chain.forEach(full::ingestBackfill);
      full.finishBackfill();
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), wire(opts, backend), decoder);
      AccountingCheckpointStore.Loaded cp = AccountingCheckpointStore.read(projDir).orElseThrow();
      assertEquals(block2.point(), cp.tip());
      assertTrue(cp.hasCompleteStake());

      // …but a rebuilt index sits only at block1 (behind the checkpoint at block2). Realign, not
      // reset.
      Path rocksDir2 = dir.resolve("rocksdb2");
      Map<String, String> opts2 = opts(rocksDir2);
      java.nio.file.Files.createDirectories(
          rocksDir2.resolve(RocksDbBackendFactory.PROJECTIONS_DIR));
      java.nio.file.Files.copy(
          projDir.resolve("accounting.cbor"),
          rocksDir2.resolve(RocksDbBackendFactory.PROJECTIONS_DIR).resolve("accounting.cbor"));
      java.nio.file.Files.copy(
          projDir.resolve("accounting.properties"),
          rocksDir2
              .resolve(RocksDbBackendFactory.PROJECTIONS_DIR)
              .resolve("accounting.properties"));
      try (IndexBackend behind = new RocksDbBackendFactory().open(opts2)) {
        IndexIngestor lagging = new IndexIngestor(behind.liveIndex());
        lagging.ingestBackfill(block0);
        lagging.ingestBackfill(block1);
        lagging.finishBackfill();

        BeanIndexMain.RuntimeProjections restart = wire(opts2, behind);
        assertEquals(
            1L,
            restart.accounting().currentEpoch(),
            "realigned at the ahead checkpoint's epoch 1 — NOT reset to genesis (epoch 0)");
        assertFalse(
            restart.accountingCatchup().needed(),
            "an ahead checkpoint plans no forward catch-up (the backfill realigns it)");
      }
    }
  }

  /**
   * Negative: a corrupt/unreadable checkpoint → treated as absent, fall back to the genesis seed.
   */
  @Test
  void corruptCheckpointFallsBackToGenesis() throws Exception {
    List<IngestBlock> chain = List.of(block0, block1);
    Path rocksDir = dir.resolve("rocksdb");
    Path projDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts = opts(rocksDir);

    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      for (IngestBlock b : chain) {
        db.append(b.blockNo(), b.point().slot(), b.point().hash(), new byte[] {1}, new byte[] {2});
      }
      ImmutableDbBackfill.BlockDecoder decoder = sb -> Optional.of(chain.get((int) sb.blockNo()));
      IndexIngestor ingestor = new IndexIngestor(backend.liveIndex());
      chain.forEach(ingestor::ingestBackfill);
      ingestor.finishBackfill();

      // Write a real checkpoint at the tip, then corrupt the payload (keeping the manifest → a
      // sha256 mismatch): loadOrEmpty treats it as absent (never a partially-restored state).
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), wire(opts, backend), decoder);
      Path cbor = projDir.resolve("accounting.cbor");
      assertTrue(Files.isRegularFile(cbor), "the checkpoint was written");
      Files.write(cbor, "not a valid checkpoint".getBytes(java.nio.charset.StandardCharsets.UTF_8));

      BeanIndexMain.RuntimeProjections restart = wire(opts, backend);
      assertEquals(
          0L,
          restart.accounting().currentEpoch(),
          "a corrupt checkpoint is ignored → genesis seed (epoch 0)");
      assertTrue(restart.accountingCatchup().needed());
      assertNull(
          restart.accountingCatchup().resumeAfter(), "genesis re-fold (resumeAfter == null)");
    }
  }

  /**
   * Task&nbsp;#81 (the gap #73 left open): a from-genesis-seeded projection must be marked as
   * holding the complete incremental stake, and the <em>periodic / shutdown</em> checkpoint write
   * ({@link BeanIndexMain#persistAccountingCheckpoint}) must then keep the checkpoint COMPLETE (v2)
   * — before the fix that write hard-coded the incomplete (v1) form, silently downgrading the
   * complete checkpoint the bootstrap fold wrote, so a boundary-crossing restart re-folded from
   * genesis.
   */
  @Test
  void genesisSeededProjectionMarksCompleteAndThePeriodicWriteStaysComplete() throws Exception {
    List<IngestBlock> chain = List.of(block0, block1);
    Path rocksDir = dir.resolve("rocksdb");
    Path projDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts = opts(rocksDir);

    try (ImmutableDb db = new ImmutableDb(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      for (IngestBlock b : chain) {
        db.append(b.blockNo(), b.point().slot(), b.point().hash(), new byte[] {1}, new byte[] {2});
      }
      ImmutableDbBackfill.BlockDecoder decoder = sb -> Optional.of(chain.get((int) sb.blockNo()));
      IndexIngestor ingestor = new IndexIngestor(backend.liveIndex());
      chain.forEach(ingestor::ingestBackfill);
      ingestor.finishBackfill();

      // From-genesis wiring: the projection holds the complete incremental stake.
      BeanIndexMain.RuntimeProjections proj = wire(opts, backend);
      assertTrue(
          proj.accounting().holdsCompleteStake(),
          "a from-genesis-seeded projection holds the complete incremental stake (#81)");

      // Bootstrap catch-up folds genesis→tip and writes the first (complete) checkpoint.
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), proj, decoder);

      // Now the PERIODIC / SHUTDOWN write (the path pre-#81 downgraded to an incomplete v1).
      LedgerAccountingProjection acc = proj.accounting();
      BeanIndexMain.persistAccountingCheckpoint(projDir, acc.tip().orElseThrow(), acc);

      assertTrue(
          AccountingCheckpointStore.read(projDir).orElseThrow().hasCompleteStake(),
          "the periodic/shutdown checkpoint preserves the complete stake — no v1 downgrade (#81)");
    }
  }

  /**
   * The pure completeness decision (task&nbsp;#81): the two complete states (a complete-checkpoint
   * restore, or a from-genesis seed not itself restored) vs the incomplete ones (a snapshot seed, a
   * v1 restore, or nothing seeded).
   */
  @Test
  void completeStakeDecisionMatrix() {
    IndexPoint snapshotPoint = block1.point();
    // complete-checkpoint restore ⇒ complete (regardless of the seed flags).
    assertTrue(BeanIndexMain.holdsCompleteFromGenesisStake(true, false, null, true));
    // from-genesis seed, not restored ⇒ complete.
    assertTrue(BeanIndexMain.holdsCompleteFromGenesisStake(false, true, null, false));
    // snapshot seed (non-null resume-after) ⇒ incomplete.
    assertFalse(BeanIndexMain.holdsCompleteFromGenesisStake(false, true, snapshotPoint, false));
    // v1 restore (restored but not complete) ⇒ incomplete.
    assertFalse(BeanIndexMain.holdsCompleteFromGenesisStake(false, true, null, true));
    // nothing seeded ⇒ incomplete.
    assertFalse(BeanIndexMain.holdsCompleteFromGenesisStake(false, false, null, false));
  }
}
