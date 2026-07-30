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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.BeanIndexMain;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (task&nbsp;#52). On a persisted {@code --backend=rocksdb} indexer the index tip is
 * durable per-block, but the ledger-accounting checkpoint (σ / rewards / pots) is written only
 * periodically at the index tip — so on restart the checkpoint routinely <b>lags</b> the index tip
 * by the blocks folded since the last periodic write. The old restore path required the checkpoint
 * tip to <em>exactly</em> equal the index tip, so the lagging checkpoint was ignored and σ /
 * rewards / pots were re-folded from genesis on <b>every</b> start (mainnet ≈ 45 min), never using
 * the checkpoint it had just written.
 *
 * <p>The fix (pinned here end-to-end through the real wiring — {@link
 * BeanIndexMain#assembleRuntimeProjections} + {@link BeanIndexMain#catchUpAccounting}) tolerates a
 * lagging checkpoint: it restores the {@link com.zw3rk.bean.ledger.conway.LedgerState} at the
 * checkpoint tip and catches the projection up over {@code (checkpointTip, indexTip]} via the same
 * two-stage bootstrap catch-up the genesis path uses (here the gap blocks are in the settled store,
 * so the ImmutableDB stage closes it) — <b>without re-seeding from genesis / re-folding from epoch
 * 0</b>. (Task&nbsp;#73 later made this from-genesis checkpoint <em>complete</em>: the catch-up now
 * restores the incremental stake + lifetime accumulators from the checkpoint rather than
 * re-deriving the stake from the index and losing the accumulators — the assertions below reflect
 * that.)
 *
 * <p>The two phases model a real restart: a prior run persists the index at {@code checkpointTip}
 * and checkpoints accounting there; the live follow then advances the (durable) index past it to
 * {@code indexTip} while the periodic checkpoint still lags; the restart must restore + catch up.
 */
final class Regression_task52_accounting_checkpoint_lag_catchup {

  private static final HexFormat HEX = HexFormat.of();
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
        Arrays.stream(txs).map(Regression_task52_accounting_checkpoint_lag_catchup::btx).toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 6, 0, POOL_A);
  }

  private static SettledBlockReader reader(Path root, List<IngestBlock> chain) {
    try (ImmutableDb db = new ImmutableDb(root)) {
      for (IngestBlock block : chain) {
        db.append(
            block.blockNo(),
            block.point().slot(),
            block.point().hash(),
            new byte[] {1},
            new byte[] {2});
      }
    }
    return SettledBlockReader.open(root);
  }

  @Test
  void laggingCheckpointRestoresAndCatchesUpWithoutReSeedingFromGenesis() throws Exception {
    // Preview epochs are 86400 slots. block0 @ 10 (epoch 0) then block1 @ 90000 (epoch 1 — one
    // boundary): the "prior run" checkpoints accounting at block1. The live follow then advances
    // the durable index to block2 @ 95000 (still epoch 1), so the gap stays WITHIN epoch 1.
    IngestBlock block0 = block(10, 0xA1, 0, produce(0xA1, 0x11, 100L), produce(0xA2, 0x22, 200L));
    IngestBlock block1 = block(90_000, 0xB1, 1);
    IngestBlock block2 = block(95_000, 0xC1, 2);
    List<IngestBlock> chain = List.of(block0, block1, block2);
    IndexPoint checkpointTip = block1.point();
    IndexPoint indexTip = block2.point();

    Path shelley = Files.writeString(dir.resolve("shelley-genesis.json"), SHELLEY_JSON);
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path rocksDir = dir.resolve("rocksdb");
    Path projDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts =
        Map.of(
            "--backend", "rocksdb",
            "--rocksdb-dir", rocksDir.toString(),
            "--shelley-genesis", shelley.toString(),
            "--byron-genesis", byron.toString());

    try (SettledBlockReader db = reader(dir.resolve("imm.dat"), chain);
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      // The settled store holds the whole chain (the ImmutableDB stage folds the gap).
      ImmutableDbBackfill.BlockDecoder decoder =
          sb -> Optional.of(chain.get((int) sb.blockNumber()));
      IndexIngestor ingestor = new IndexIngestor(backend.liveIndex());

      // --- PRIOR RUN: persist the index at checkpointTip and checkpoint accounting there. ---
      ingestor.ingestBackfill(block0);
      ingestor.ingestBackfill(block1);
      ingestor.finishBackfill();
      assertEquals(
          checkpointTip, backend.liveIndex().tip().orElseThrow(), "index at checkpointTip");

      BeanIndexMain.RuntimeProjections prior =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), prior, decoder);
      assertEquals(
          checkpointTip,
          AccountingCheckpointStore.read(projDir).orElseThrow().tip(),
          "the prior run checkpointed accounting at checkpointTip");

      // --- LIVE FOLLOW: the durable index advances past the (still-lagging) checkpoint. ---
      ingestor.ingestBackfill(block2);
      ingestor.finishBackfill();
      assertEquals(indexTip, backend.liveIndex().tip().orElseThrow(), "index advanced to indexTip");
      assertEquals(
          checkpointTip,
          AccountingCheckpointStore.read(projDir).orElseThrow().tip(),
          "the accounting checkpoint still lags at checkpointTip");

      // --- RESTART: the bug re-seeded from genesis; the fix restores + catches up the gap. ---
      BeanIndexMain.RuntimeProjections restart =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());

      // Restored at the checkpoint epoch (1), NOT re-seeded to genesis (epoch 0): the catch-up
      // resumes FROM the checkpoint tip (not null = genesis). Task #73: this from-genesis
      // checkpoint
      // is COMPLETE, so the catch-up restores the incremental stake rather than re-deriving it, and
      // re-checkpoints the full state at the new index tip.
      assertEquals(
          1L,
          restart.accounting().currentEpoch(),
          "restored at the checkpoint epoch, not re-seeded to genesis (epoch 0)");
      assertEquals(
          Optional.of(checkpointTip),
          restart.accounting().tip(),
          "positioned at the restored checkpoint tip (a genesis seed would be empty)");
      assertTrue(restart.accountingCatchup().needed(), "a catch-up is planned");
      assertEquals(
          checkpointTip,
          restart.accountingCatchup().resumeAfter(),
          "catch up FROM the checkpoint tip — NOT from genesis (which would be null)");
      assertFalse(
          restart.accountingCatchup().rebuildIncrementalStake(),
          "task #73: the complete checkpoint restores the stake (no re-derive from the index)");
      assertTrue(
          restart.accountingCatchup().captureCompleteStake(),
          "task #73: the delta re-checkpoints the full state at the new index tip");

      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), restart, decoder);

      // Caught up to the index tip, still epoch 1 (no spurious re-tick), not degraded.
      assertEquals(Optional.of(indexTip), restart.accounting().tip(), "caught up to the index tip");
      assertEquals(1L, restart.accounting().currentEpoch(), "still epoch 1 — no spurious re-tick");
      assertFalse(restart.accounting().isDegraded(), "the projection is healthy, not degraded");

      // No genesis re-fold: the catch-up resumed FROM the checkpoint tip (asserted above), not from
      // genesis. Task #73: the monotone lifetime count (POOL_A's block at the epoch-0 boundary) is
      // now RESTORED from the checkpoint's accumulators (= its correct value 1), rather than reset
      // to
      // 0 as #52 did — the served lifetime surfaces no longer restart under-counted.
      assertEquals(
          1L,
          restart.accounting().lifetimeBlocksOf(HEX.formatHex(POOL_A)),
          "the lifetime count is restored from the checkpoint (task #73), not lost");

      // The incremental (UTxO) stake was restored from the complete checkpoint (task #73).
      assertEquals(
          100L,
          restart.accounting().utxoStakeOf(Credential.keyHash(filled(28, 0x11))),
          "incremental stake restored from the checkpoint (cred 0x11)");
      assertEquals(
          200L,
          restart.accounting().utxoStakeOf(Credential.keyHash(filled(28, 0x22))),
          "incremental stake restored from the checkpoint (cred 0x22)");

      // The checkpoint advanced to the index tip, so the next restart restores at the tip.
      assertEquals(
          indexTip,
          AccountingCheckpointStore.read(projDir).orElseThrow().tip(),
          "checkpoint advanced to the index tip after the catch-up");
    }
  }
}
