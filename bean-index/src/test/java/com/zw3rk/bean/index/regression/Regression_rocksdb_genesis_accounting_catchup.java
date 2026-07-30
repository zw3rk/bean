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
import static org.junit.jupiter.api.Assertions.assertNull;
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
 * Regression (§W2c). A persisted {@code --backend=rocksdb} indexer that follows a relay with the
 * complete Byron/Shelley/Alonzo/Conway genesis set (and {@code --immutabledb}) but <b>no</b> {@code
 * --from-genesis} / {@code --snapshot} — the production unit — used to leave every
 * ledger-accounting field stubbed: the accounting seed fired only under {@code --from-genesis} /
 * {@code --snapshot} / a tip-matching checkpoint, none of which that unit hits, so {@code
 * currentEpoch == -1}.
 *
 * <p>Two fixes are pinned here end-to-end through the real wiring ({@link
 * BeanIndexMain#assembleRuntimeProjections} + {@link BeanIndexMain#catchUpAccounting}): (1) the
 * complete genesis set now seeds accounting on the persistent backend without {@code
 * --from-genesis}, and (2) the bootstrap catch-up folds the settled store into the seeded
 * projection up to the persisted index tip {@code T} and checkpoints there — so the tip and epoch
 * advance while genesis-seeded pots remain available, and a restart restores instantly. Before the
 * fix the projection would sit at {@code currentEpoch == -1} forever.
 */
final class Regression_rocksdb_genesis_accounting_catchup {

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
  void rocksDbGenesisInstanceCatchesAccountingUpToTheIndexTip() throws Exception {
    // Two transaction-empty blocks cross one Preview epoch boundary, isolating genesis bootstrap
    // and settled catch-up control flow from transaction projection.
    List<IngestBlock> chain =
        List.of(
            block(10, 0xA1, 0),
            block(90_000, 0xB1, 1)); // epoch 1 (86400-slot Preview epoch) ⇒ one boundary crossed
    IndexPoint tip = chain.get(1).point();

    Path shelley =
        writeResource(dir.resolve("shelley-genesis.json"), "/genesis/preview-shelley-genesis.json");
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path alonzo =
        writeResource(dir.resolve("alonzo-genesis.json"), "/genesis/preview-alonzo-genesis.json");
    Path conway =
        writeResource(dir.resolve("conway-genesis.json"), "/genesis/preview-conway-genesis.json");
    Path rocksDir = dir.resolve("rocksdb");
    Map<String, String> opts =
        Map.of(
            "--backend", "rocksdb",
            "--rocksdb-dir", rocksDir.toString(),
            "--shelley-genesis", shelley.toString(),
            "--byron-genesis", byron.toString(),
            "--alonzo-genesis", alonzo.toString(),
            "--conway-genesis", conway.toString());

    // Build the settled store the catch-up folds from (the injected decoder maps blocks by number).
    try (SettledBlockReader db = reader(dir.resolve("imm.dat"), chain);
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ImmutableDbBackfill.BlockDecoder decoder =
          sb -> Optional.of(chain.get((int) sb.blockNumber()));

      // Persist the index at T (as a prior run would have), WITHOUT feeding accounting.
      IndexIngestor seeder = new IndexIngestor(backend.liveIndex());
      chain.forEach(seeder::ingestBackfill);
      seeder.finishBackfill();
      assertEquals(tip, backend.liveIndex().tip().orElseThrow(), "index persisted at T");

      // Real wiring: the complete four-file genesis set seeds accounting on rocksdb without
      // --from-genesis and plans the catch-up. Before the fix this stayed unseeded
      // (currentEpoch == -1).
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());
      assertEquals(
          0L,
          projections.accounting().currentEpoch(),
          "complete genesis set seeds epoch 0 without --from-genesis");
      assertTrue(
          projections.accountingCatchup().needed(),
          "a catch-up is planned on the persisted backend");
      assertNull(
          projections.accountingCatchup().resumeAfter(),
          "genesis seed ⇒ fold the catch-up from origin");
      assertTrue(projections.accounting().tip().isEmpty(), "accounting still at the seed (lags T)");

      // The catch-up folds the settled store up to T and checkpoints there.
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), projections, decoder);

      assertEquals(
          tip,
          projections.accounting().tip().orElseThrow(),
          "accounting caught up to the index tip");
      assertEquals(
          1L,
          projections.accounting().currentEpoch(),
          "the boundary crossing ticked accounting past epoch 0 — no longer stubbed");
      assertTrue(projections.accounting().pots().isPresent(), "ada-pots are now real, not stubbed");

      // A settled checkpoint at T means the next restart restores instantly (paid once).
      Optional<AccountingCheckpointStore.Loaded> loaded =
          AccountingCheckpointStore.read(rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR));
      assertTrue(loaded.isPresent(), "a checkpoint was written at the caught-up tip");
      assertEquals(tip, loaded.orElseThrow().tip(), "checkpoint tip == index tip T");
    }
  }

  private static Path writeResource(Path target, String name) throws IOException {
    try (InputStream input =
        Regression_rocksdb_genesis_accounting_catchup.class.getResourceAsStream(name)) {
      if (input == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return Files.writeString(target, new String(input.readAllBytes(), StandardCharsets.UTF_8));
    }
  }
}
