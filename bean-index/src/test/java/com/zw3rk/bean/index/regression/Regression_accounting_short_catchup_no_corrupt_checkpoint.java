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
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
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
 * Regression for a short accounting catch-up followed by a live gap. The real bootstrap wiring must
 * freeze the provider-backed projection and refuse to persist its incomplete state.
 */
final class Regression_accounting_short_catchup_no_corrupt_checkpoint {

  private static final String BYRON_GENESIS =
      """
      {
        "protocolConsts": { "protocolMagic": 2 },
        "nonAvvmBalances": {
          "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth":
            "3000"
        },
        "avvmDistr": {}
      }
      """;

  @TempDir Path dir;

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo) {
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, List.of(), 2, 0);
  }

  private final IngestBlock settled = block(10, 0xA1, 0);
  private final IngestBlock idxTip = block(500, 0xB1, 7);
  private final IngestBlock liveNext = block(510, 0xB2, 8);

  private Map<String, String> opts(
      Path rocksDir, Path byron, Path shelley, Path alonzo, Path conway) {
    return Map.of(
        "--backend", "rocksdb",
        "--rocksdb-dir", rocksDir.toString(),
        "--byron-genesis", byron.toString(),
        "--shelley-genesis", shelley.toString(),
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
  void aShortCatchUpFreezesAccountingSoTheLiveGapBlockIsNotSilentlyFolded() throws Exception {
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_GENESIS);
    Path shelley =
        writeResource(dir.resolve("shelley-genesis.json"), "/genesis/preview-shelley-genesis.json");
    Path alonzo =
        writeResource(dir.resolve("alonzo-genesis.json"), "/genesis/preview-alonzo-genesis.json");
    Path conway =
        writeResource(dir.resolve("conway-genesis.json"), "/genesis/preview-conway-genesis.json");
    Path rocksDir = dir.resolve("rocksdb");
    Path projectionsDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts = opts(rocksDir, byron, shelley, alonzo, conway);
    IndexPoint settledTip = settled.point();

    try (SettledBlockReader db = settledReader(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ImmutableDbBackfill.BlockDecoder decoder =
          stored -> stored.blockNumber() == 0 ? Optional.of(settled) : Optional.empty();

      IndexIngestor seeder = new IndexIngestor(backend.liveIndex());
      seeder.ingestBackfill(settled);
      seeder.ingestBackfill(idxTip);
      seeder.finishBackfill();
      assertEquals(idxTip.point(), backend.liveIndex().tip().orElseThrow(), "index at T_idx");

      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());
      LedgerAccountingProjection accounting = projections.accounting();

      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), projections, decoder, null);

      assertTrue(accounting.isDegraded(), "short catch-up freezes accounting");
      assertEquals(settledTip, accounting.tip().orElseThrow(), "accounting remains at T_imm");

      accounting.apply(liveNext);
      assertEquals(settledTip, accounting.tip().orElseThrow(), "live gap block is not folded");
      assertEquals(
          0L,
          accounting.account(new Credential(false, Fixtures.hash28(0x33))).utxoStake(),
          "live gap cannot mutate account stake");

      BeanIndexMain.persistAccountingCheckpoint(projectionsDir, settledTip, accounting);
      assertTrue(
          AccountingCheckpointStore.loadOrEmpty(projectionsDir).isEmpty(),
          "degraded accounting is never checkpointed");
    }
  }

  private static Path writeResource(Path target, String name) throws IOException {
    try (InputStream input =
        Regression_accounting_short_catchup_no_corrupt_checkpoint.class.getResourceAsStream(name)) {
      if (input == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return Files.writeString(target, new String(input.readAllBytes(), StandardCharsets.UTF_8));
    }
  }
}
