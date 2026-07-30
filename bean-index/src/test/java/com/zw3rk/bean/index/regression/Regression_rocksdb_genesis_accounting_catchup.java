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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (§W2c). A persisted {@code --backend=rocksdb} indexer that follows a relay with {@code
 * --shelley-genesis} (and {@code --immutabledb}) but <b>no</b> {@code --from-genesis} / {@code
 * --snapshot} — the production unit — used to leave every ledger-accounting field stubbed: the
 * accounting seed fired only under {@code --from-genesis} / {@code --snapshot} / a tip-matching
 * checkpoint, none of which that unit hits, so {@code currentEpoch == -1}.
 *
 * <p>Two fixes are pinned here end-to-end through the real wiring ({@link
 * BeanIndexMain#assembleRuntimeProjections} + {@link BeanIndexMain#catchUpAccounting}): (1) {@code
 * --shelley-genesis} alone now seeds accounting on the persistent backend (no {@code
 * --from-genesis} needed), and (2) the bootstrap catch-up folds the settled store into the seeded
 * projection up to the persisted index tip {@code T} and checkpoints there — so σ / ada-pots /
 * rewards become real and a restart restores instantly. Before the fix the projection would sit at
 * {@code currentEpoch == -1} forever.
 */
final class Regression_rocksdb_genesis_accounting_catchup {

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
        Arrays.stream(txs).map(Regression_rocksdb_genesis_accounting_catchup::btx).toList();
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
  void rocksDbGenesisInstanceCatchesAccountingUpToTheIndexTip() throws Exception {
    // A two-block hand-computable chain: an epoch-0 block (slot 10) then a slot-90000 block.
    // Preview
    // epochs are 86400 slots, so slot 90000 is epoch 1 — the wiring's real epoch-of (EpochSlots for
    // "preview") ticks the seeded ledger exactly once (0 → 1), proving the accounting is no longer
    // stubbed.
    List<IngestBlock> chain =
        List.of(
            block(10, 0xA1, 0, produce(0xA1, 0x11, 100L), produce(0xA2, 0x22, 200L)),
            block(90_000, 0xB1, 1)); // epoch 1 (86400-slot Preview epoch) ⇒ one boundary crossed
    IndexPoint tip = chain.get(1).point();

    Path shelley = Files.writeString(dir.resolve("shelley-genesis.json"), SHELLEY_JSON);
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path rocksDir = dir.resolve("rocksdb");
    Map<String, String> opts =
        Map.of(
            "--backend", "rocksdb",
            "--rocksdb-dir", rocksDir.toString(),
            "--shelley-genesis", shelley.toString(),
            "--byron-genesis", byron.toString());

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

      // Real wiring: --shelley-genesis alone seeds accounting on rocksdb (the relaxation) and plans
      // the catch-up. Before the fix this stayed unseeded (currentEpoch == -1).
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());
      assertEquals(
          0L,
          projections.accounting().currentEpoch(),
          "genesis-seeded at epoch 0 WITHOUT --from-genesis (the relaxation)");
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
}
