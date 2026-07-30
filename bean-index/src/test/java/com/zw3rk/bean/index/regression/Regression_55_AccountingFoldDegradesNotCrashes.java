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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.BeanIndexMain;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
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
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for issue #55: an arbitrary exception thrown during the ledger-accounting bootstrap
 * catch-up fold must <b>DEGRADE</b> the projection, not propagate to {@code BeanIndexMain.main()}
 * and crash-loop the whole indexer.
 *
 * <p>The #54 mainnet reward-calc overflow ({@code ArithmeticException: BigInteger out of long
 * range}) propagated {@code catchUpAccounting → AccountingBootstrapCatchup →
 * ImmutableDbBackfill.run → LedgerAccountingProjection.apply} straight up to {@code main()}, so the
 * systemd unit crash-looped on every restart. The existing #31/#41 guards degrade only for a
 * contiguity gap / a truncated store; an <em>arbitrary</em> fold exception was uncaught. The fix
 * wraps the accounting bootstrap + relay catch-up so ANY fold exception marks the projection
 * degraded and startup continues — this protects every network and makes iterative multi-era
 * debugging safe (a residual bug degrades honestly instead of crash-looping).
 *
 * <p>Driven end-to-end through the real wiring ({@link BeanIndexMain#catchUpAccounting}), no
 * network. The fault is injected via a block decoder that throws mid-fold (standing in for #54's
 * in-fold overflow, or any other decode/fold fault); the healthy fold path is asserted unchanged.
 */
final class Regression_55_AccountingFoldDegradesNotCrashes {

  private static final long EPOCH = 100; // synthetic epoch length (slots)
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;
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
        new IndexPoint(slot, filled(32, hashByte)),
        blockNo,
        List.<ConwayBlockBody.BlockTransaction>of(),
        6,
        0,
        POOL_A);
  }

  // The settled store holds the genesis block (blockNo 0), which is also the persisted index tip:
  // a clean full catch-up (no lag) — so the healthy path reaches the tip and checkpoints.
  private final IngestBlock settled = block(10, 0xA1, 0);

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

  private SettledBlockReader seedIndexAndStore(Path root, IndexBackend backend) throws Exception {
    try (ImmutableDb db = new ImmutableDb(root)) {
      db.append(
          settled.blockNo(),
          settled.point().slot(),
          settled.point().hash(),
          new byte[] {1},
          new byte[] {2});
    }
    // Persist the index at T (= the settled tip), so the freshly seeded accounting is behind it and
    // a catch-up is needed.
    IndexIngestor seeder = new IndexIngestor(backend.liveIndex());
    seeder.ingestBackfill(settled);
    seeder.finishBackfill();
    return SettledBlockReader.open(root);
  }

  /**
   * The fix: a decoder that throws mid-fold (the #54 class of fault) must degrade the projection,
   * not escape {@code catchUpAccounting}. Before the fix this exception propagated to {@code
   * main()} and crash-looped the indexer.
   */
  @Test
  void aFoldExceptionDegradesTheProjectionAndStartupCompletes() throws Exception {
    Path shelley =
        writeResource(dir.resolve("shelley-genesis.json"), "/genesis/preview-shelley-genesis.json");
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path alonzo =
        writeResource(dir.resolve("alonzo-genesis.json"), "/genesis/preview-alonzo-genesis.json");
    Path conway =
        writeResource(dir.resolve("conway-genesis.json"), "/genesis/preview-conway-genesis.json");
    Path rocksDir = dir.resolve("rocksdb");
    Path projectionsDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts = opts(rocksDir, shelley, byron, alonzo, conway);

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts);
        SettledBlockReader db = seedIndexAndStore(dir.resolve("imm.dat"), backend)) {
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());
      LedgerAccountingProjection accounting = projections.accounting();

      // Inject a fold-time fault: exactly the exception class #54 threw from the reward calc.
      ImmutableDbBackfill.BlockDecoder throwing =
          sb -> {
            throw new ArithmeticException("BigInteger out of long range");
          };

      // The wiring must NOT let this escape (it would have crash-looped main()); startup continues.
      assertDoesNotThrow(
          () ->
              BeanIndexMain.catchUpAccounting(
                  opts, db, backend.liveIndex(), projections, throwing, null),
          "an arbitrary fold exception must not propagate out of catchUpAccounting");

      assertTrue(accounting.isDegraded(), "the fold fault degraded the accounting projection");
      assertTrue(
          accounting.degradedReason().orElse("").contains("accounting catch-up failed"),
          "the degrade reason names the catch-up failure: " + accounting.degradedReason());
      // A degraded projection is never checkpointed — no corrupt/partial checkpoint is pinned.
      assertTrue(
          AccountingCheckpointStore.read(projectionsDir).isEmpty(),
          "a degraded projection writes no checkpoint");
    }
  }

  /** The healthy fold path is unchanged: a clean catch-up reaches the tip, not degraded. */
  @Test
  void aCleanFoldReachesTheTipAndIsNotDegraded() throws Exception {
    Path shelley =
        writeResource(dir.resolve("shelley-genesis.json"), "/genesis/preview-shelley-genesis.json");
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path alonzo =
        writeResource(dir.resolve("alonzo-genesis.json"), "/genesis/preview-alonzo-genesis.json");
    Path conway =
        writeResource(dir.resolve("conway-genesis.json"), "/genesis/preview-conway-genesis.json");
    Path rocksDir = dir.resolve("rocksdb");
    Map<String, String> opts = opts(rocksDir, shelley, byron, alonzo, conway);

    try (IndexBackend backend = new RocksDbBackendFactory().open(opts);
        SettledBlockReader db = seedIndexAndStore(dir.resolve("imm.dat"), backend)) {
      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());
      LedgerAccountingProjection accounting = projections.accounting();

      // A clean decoder that folds the settled block: the catch-up reaches the index tip.
      ImmutableDbBackfill.BlockDecoder clean =
          sb -> sb.blockNumber() == 0 ? Optional.of(settled) : Optional.empty();

      assertDoesNotThrow(
          () ->
              BeanIndexMain.catchUpAccounting(
                  opts, db, backend.liveIndex(), projections, clean, null));

      assertFalse(accounting.isDegraded(), "a clean fold does not degrade the projection");
      assertTrue(
          accounting.tip().map(settled.point()::equals).orElse(false),
          "accounting reached the index tip");
    }
  }

  private static Path writeResource(Path target, String name) throws IOException {
    try (InputStream input =
        Regression_55_AccountingFoldDegradesNotCrashes.class.getResourceAsStream(name)) {
      if (input == null) {
        throw new IllegalStateException("missing test resource " + name);
      }
      return Files.writeString(target, new String(input.readAllBytes(), StandardCharsets.UTF_8));
    }
  }
}
