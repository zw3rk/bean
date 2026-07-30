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
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.ChainSyncFollower;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (task #34). The stage-2 relay gap fetch ({@code AccountingRelayCatchup}) aborted on
 * the first mid-fetch connection drop: in production the relay dropped the long block-fetch
 * connection after ~433 of ~26K gap blocks ({@code MuxException: mux channel closed}), the fetch
 * returned {@code PEER_ERROR}, and the projection was degraded (frozen) — it never reached the live
 * tip and re-folded from genesis on every restart.
 *
 * <p>The fix <b>reconnects and resumes from the last-folded tip</b> (each fresh {@code stream()}
 * opens a new connection), bounded by a retry budget. Pinned end-to-end through the real wiring
 * ({@link BeanIndexMain#catchUpAccounting}) with a scripted relay that drops mid-gap then, on the
 * reconnect, resumes and completes — the accounting reaches the index tip and checkpoints (was
 * degraded before). The negative pins that exhausting the retry budget degrades cleanly (honest),
 * no checkpoint.
 */
final class Regression_34_relay_catchup_retry_resume {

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
        Arrays.stream(txs).map(Regression_34_relay_catchup_retry_resume::btx).toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 6, 0, POOL_A);
  }

  // The settled store holds ONLY the epoch-0 block (T_imm, slot 10). The index is persisted at
  // T_idx
  // (slot 90000 = epoch 1). The gap (T_imm, T_idx] is TWO blocks so a drop can land MID-gap: gap1
  // (slot 20, still epoch 0) then gap2 (slot 90000, the boundary crossing = T_idx).
  private final IngestBlock settled =
      block(10, 0xA1, 0, produce(0xA1, 0x11, 100L), produce(0xA2, 0x22, 200L));
  private final IngestBlock gap1 = block(20, 0xA2, 1);
  private final IngestBlock gap2 = block(90_000, 0xB1, 2);

  private SettledBlockReader settledReader(Path root) {
    try (ImmutableDb db = new ImmutableDb(root)) {
      db.append(
          settled.blockNo(),
          settled.point().slot(),
          settled.point().hash(),
          new byte[] {1},
          new byte[] {2});
    }
    return SettledBlockReader.open(root);
  }

  private Map<String, String> opts(Path rocksDir, Path shelley, Path byron, long maxRetries) {
    return Map.of(
        "--backend", "rocksdb",
        "--rocksdb-dir", rocksDir.toString(),
        "--shelley-genesis", shelley.toString(),
        "--byron-genesis", byron.toString(),
        // Deterministic + fast: run the fetch inline (no idle watchdog) with no reconnect backoff.
        "--relay-catchup-timeout-sec", "0",
        "--relay-catchup-retry-backoff-sec", "0",
        "--relay-catchup-max-retries", Long.toString(maxRetries));
  }

  /** A scripted relay: drops mid-gap on the first stream(), then resumes to completion. */
  private static final class DropThenResume implements ChainSyncFollower.BlockSource {
    private final IndexPoint firstFrom;
    private final IngestBlock g1;
    private final IngestBlock g2;
    final AtomicInteger calls = new AtomicInteger();

    DropThenResume(IndexPoint firstFrom, IngestBlock g1, IngestBlock g2) {
      this.firstFrom = firstFrom;
      this.g1 = g1;
      this.g2 = g2;
    }

    @Override
    public void stream(Optional<IndexPoint> resumeFrom, Consumer<ChainEvent> sink)
        throws Exception {
      int call = calls.incrementAndGet();
      if (call == 1) {
        assertEquals(Optional.of(firstFrom), resumeFrom, "first fetch intersects at T_imm");
        sink.accept(new ChainEvent.RollForward(g1));
        throw new java.io.IOException("mux channel closed"); // the relay drops the connection
      }
      assertEquals(
          Optional.of(g1.point()), resumeFrom, "the reconnect resumes from the last-folded tip");
      sink.accept(new ChainEvent.RollForward(g1)); // re-delivered intersection block — must skip
      sink.accept(new ChainEvent.RollForward(g2));
    }
  }

  @Test
  void aMidGapDropIsRetriedAndTheResumedFetchReachesTheIndexTipAndCheckpoints() throws Exception {
    IndexPoint tImm = settled.point();
    IndexPoint tIdx = gap2.point();
    Path shelley = Files.writeString(dir.resolve("shelley-genesis.json"), SHELLEY_JSON);
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path rocksDir = dir.resolve("rocksdb");
    Map<String, String> opts = opts(rocksDir, shelley, byron, 5);

    try (SettledBlockReader db = settledReader(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ImmutableDbBackfill.BlockDecoder decoder =
          sb -> sb.blockNumber() == 0 ? Optional.of(settled) : Optional.empty();

      // Persist the index at T_idx (as a prior live-follow run would), WITHOUT feeding accounting.
      IndexIngestor seeder = new IndexIngestor(backend.liveIndex());
      seeder.ingestBackfill(settled);
      seeder.ingestBackfill(gap1);
      seeder.ingestBackfill(gap2);
      seeder.finishBackfill();
      assertEquals(tIdx, backend.liveIndex().tip().orElseThrow(), "index persisted at T_idx");

      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());

      DropThenResume relay = new DropThenResume(tImm, gap1, gap2);
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), projections, decoder, relay);

      assertEquals(2, relay.calls.get(), "one drop + one successful reconnect");
      assertEquals(
          tIdx,
          projections.accounting().tip().orElseThrow(),
          "accounting reached the index tip across the reconnect (was degraded before the fix)");
      assertEquals(
          1L, projections.accounting().currentEpoch(), "the boundary block ticked to ep 1");
      assertFalse(projections.accounting().isDegraded(), "not degraded — the gap closed");
      Optional<AccountingCheckpointStore.Loaded> loaded =
          AccountingCheckpointStore.read(rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR));
      assertTrue(loaded.isPresent(), "a checkpoint was written at the caught-up tip");
      assertEquals(tIdx, loaded.orElseThrow().tip(), "checkpoint tip == index tip T_idx");
    }
  }

  @Test
  void exhaustingTheRetryBudgetDegradesCleanlyWithNoCheckpoint() throws Exception {
    IndexPoint tImm = settled.point();
    IndexPoint tIdx = gap2.point();
    Path shelley = Files.writeString(dir.resolve("shelley-genesis.json"), SHELLEY_JSON);
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path rocksDir = dir.resolve("rocksdb");
    Map<String, String> opts = opts(rocksDir, shelley, byron, 2); // 3 attempts total

    try (SettledBlockReader db = settledReader(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ImmutableDbBackfill.BlockDecoder decoder =
          sb -> sb.blockNumber() == 0 ? Optional.of(settled) : Optional.empty();

      IndexIngestor seeder = new IndexIngestor(backend.liveIndex());
      seeder.ingestBackfill(settled);
      seeder.ingestBackfill(gap1);
      seeder.ingestBackfill(gap2);
      seeder.finishBackfill();
      assertEquals(tIdx, backend.liveIndex().tip().orElseThrow(), "index persisted at T_idx");

      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());

      // A relay that drops on EVERY connection — the gap can never close.
      AtomicInteger calls = new AtomicInteger();
      ChainSyncFollower.BlockSource alwaysDrops =
          (resumeFrom, sink) -> {
            calls.incrementAndGet();
            throw new java.io.IOException("mux channel closed");
          };

      BeanIndexMain.catchUpAccounting(
          opts, db, backend.liveIndex(), projections, decoder, alwaysDrops);

      assertEquals(3, calls.get(), "bounded to maxAttempts (retries + 1), not an infinite spin");
      assertEquals(
          tImm,
          projections.accounting().tip().orElseThrow(),
          "accounting stays as-of T_imm — the gap never closed");
      assertTrue(
          projections.accounting().isDegraded(),
          "the projection is degraded honestly after exhausting the retries");
      assertTrue(
          AccountingCheckpointStore.read(rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR))
              .isEmpty(),
          "NO checkpoint after exhausting the retries");
    }
  }
}
