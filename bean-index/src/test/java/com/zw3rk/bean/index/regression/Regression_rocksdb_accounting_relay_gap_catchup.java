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
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (task #28). A persisted {@code --backend=rocksdb} indexer whose settled block store
 * ({@code --immutabledb}) is a periodically-refreshed static store <b>lags the persisted index
 * tip</b> {@code T_idx} (observed ~5 epochs). Before the fix the accounting bootstrap catch-up
 * folded only the settled store, landing at {@code T_imm < T_idx}, and never checkpointed (the
 * checkpoint fires only at {@code T_idx}) — so the accounting projection re-folded from genesis on
 * <em>every</em> restart and served as-of the stale {@code T_imm}.
 *
 * <p>The gap blocks {@code (T_imm, T_idx]} are persisted nowhere (the index stores only derived
 * match data, the in-memory tip block store is empty at startup), so the fix <b>re-fetches them
 * from the relay</b> and folds them into the accounting projection, then checkpoints at {@code
 * T_idx}. Pinned end-to-end through the real wiring ({@link
 * BeanIndexMain#assembleRuntimeProjections} + {@link BeanIndexMain#catchUpAccounting}) with a
 * scripted relay source (the {@code N2nBlockSource} seam) — no socket. The negative ({@code source
 * == null}, i.e. no {@code --relay-host}) pins the unchanged fallback: no gap fetch, no checkpoint,
 * accounting as-of {@code T_imm}.
 */
final class Regression_rocksdb_accounting_relay_gap_catchup {

  private static final byte[] POOL_A = filled(28, 0xAA);

  private static final String BYRON_JSON =
      """
      {
        "protocolConsts": { "protocolMagic": 2 },
        "nonAvvmBalances": {
          "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth":
            "30000000000000000"
        },
        "avvmDistr": {}
      }
      """;

  @TempDir Path dir;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo) {
    return new IngestBlock(
        new IndexPoint(slot, filled(32, hashByte)), blockNo, List.of(), 6, 0, POOL_A);
  }

  // Both fixture blocks are transaction-empty. The settled store ends in epoch 0 at T_imm; the
  // persisted index ends after the Preview epoch boundary at T_idx. Catch-up must close that
  // one-block relay gap.
  private final IngestBlock settled = block(10, 0xA1, 0);
  private final IngestBlock gap = block(90_000, 0xB1, 1);

  private Map<String, String> opts(
      Path rocksDir, Path shelley, Path byron, Path alonzo, Path conway) {
    return Map.of(
        "--backend", "rocksdb",
        "--rocksdb-dir", rocksDir.toString(),
        "--shelley-genesis", shelley.toString(),
        "--byron-genesis", byron.toString(),
        "--alonzo-genesis", alonzo.toString(),
        "--conway-genesis", conway.toString());
  }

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

  @Test
  void immutableDbLaggingTheIndexTipReachesItViaTheRelayAndCheckpoints() throws Exception {
    IndexPoint tImm = settled.point();
    IndexPoint tIdx = gap.point();
    Path shelley =
        writeResource(dir.resolve("shelley-genesis.json"), "/genesis/preview-shelley-genesis.json");
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path alonzo =
        writeResource(dir.resolve("alonzo-genesis.json"), "/genesis/preview-alonzo-genesis.json");
    Path conway =
        writeResource(dir.resolve("conway-genesis.json"), "/genesis/preview-conway-genesis.json");
    Path rocksDir = dir.resolve("rocksdb");
    Map<String, String> opts = opts(rocksDir, shelley, byron, alonzo, conway);

    try (SettledBlockReader db = settledReader(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      // The settled store holds ONLY the epoch-0 block (the periodic build lagged): T_imm.
      // Stage-1 decoder maps the (single) stored block back by number.
      ImmutableDbBackfill.BlockDecoder decoder =
          sb -> sb.blockNumber() == 0 ? Optional.of(settled) : Optional.empty();

      // Persist the index at T_idx (as a prior live-follow run would have), WITHOUT feeding
      // accounting — index ahead of the settled store.
      IndexIngestor seeder = new IndexIngestor(backend.liveIndex());
      seeder.ingestBackfill(settled);
      seeder.ingestBackfill(gap);
      seeder.finishBackfill();
      assertEquals(tIdx, backend.liveIndex().tip().orElseThrow(), "index persisted at T_idx");

      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());
      assertEquals(0L, projections.accounting().currentEpoch(), "genesis-seeded at epoch 0");
      assertTrue(
          projections.accountingCatchup().needed(),
          "a catch-up is planned on the persisted backend");

      // The scripted relay supplies the gap block (T_imm, T_idx] — the seam the live follow uses.
      ChainSyncFollower.BlockSource relay =
          (resumeFrom, sink) -> {
            assertEquals(
                Optional.of(tImm), resumeFrom, "relay fetch intersects at the settled tip");
            sink.accept(new ChainEvent.RollForward(gap));
          };

      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), projections, decoder, relay);

      assertEquals(
          tIdx,
          projections.accounting().tip().orElseThrow(),
          "accounting caught up to the index tip via the relay gap fetch");
      assertEquals(
          1L,
          projections.accounting().currentEpoch(),
          "the fetched boundary block ticked accounting past epoch 0 — no longer stubbed");
      assertTrue(projections.accounting().pots().isPresent(), "ada-pots are now real");

      Optional<AccountingCheckpointStore.Loaded> loaded =
          AccountingCheckpointStore.read(rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR));
      assertTrue(loaded.isPresent(), "a checkpoint was written at the caught-up tip");
      assertEquals(tIdx, loaded.orElseThrow().tip(), "checkpoint tip == index tip T_idx");
    }
  }

  @Test
  void withoutARelayTheGapStaysOpenAndNoCheckpointIsWritten() throws Exception {
    IndexPoint tImm = settled.point();
    IndexPoint tIdx = gap.point();
    Path shelley =
        writeResource(dir.resolve("shelley-genesis.json"), "/genesis/preview-shelley-genesis.json");
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path alonzo =
        writeResource(dir.resolve("alonzo-genesis.json"), "/genesis/preview-alonzo-genesis.json");
    Path conway =
        writeResource(dir.resolve("conway-genesis.json"), "/genesis/preview-conway-genesis.json");
    Path rocksDir = dir.resolve("rocksdb");
    Map<String, String> opts = opts(rocksDir, shelley, byron, alonzo, conway);

    try (SettledBlockReader db = settledReader(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ImmutableDbBackfill.BlockDecoder decoder =
          sb -> sb.blockNumber() == 0 ? Optional.of(settled) : Optional.empty();

      IndexIngestor seeder = new IndexIngestor(backend.liveIndex());
      seeder.ingestBackfill(settled);
      seeder.ingestBackfill(gap);
      seeder.finishBackfill();
      assertEquals(tIdx, backend.liveIndex().tip().orElseThrow(), "index persisted at T_idx");

      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());

      // No relay source (mirrors no --relay-host): the gap stays open, exactly as before task #28.
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), projections, decoder, null);

      assertEquals(
          tImm,
          projections.accounting().tip().orElseThrow(),
          "accounting serves as-of the settled tip T_imm (gap not closed)");
      assertTrue(
          AccountingCheckpointStore.read(rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR))
              .isEmpty(),
          "NO checkpoint without a relay — re-folded next start (unchanged behaviour)");
    }
  }

  private static Path writeResource(Path target, String name) throws IOException {
    try (InputStream input =
        Regression_rocksdb_accounting_relay_gap_catchup.class.getResourceAsStream(name)) {
      if (input == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return Files.writeString(target, new String(input.readAllBytes(), StandardCharsets.UTF_8));
    }
  }
}
