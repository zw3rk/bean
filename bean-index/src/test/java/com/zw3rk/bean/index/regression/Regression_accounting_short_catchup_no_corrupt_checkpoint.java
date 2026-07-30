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
import com.zw3rk.bean.index.GenesisAccounting;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.backend.IndexBackend;
import com.zw3rk.bean.index.backend.RocksDbBackendFactory;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.ingest.ChainSyncFollower;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.IndexIngestor;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (adversarial review). A ledger-accounting catch-up that lands <b>short</b> of the
 * persisted index tip {@code T_idx} used to corrupt a tip-matching checkpoint. When stage&nbsp;1
 * folds only to the settled-store tip {@code T_imm} (or the relay stage returns a non-{@code
 * REACHED_TIP} outcome), the projection was left at {@code T' < T_idx} — but it stayed the live-bus
 * subscriber. The live follow then resumed from {@code index.tip() == T_idx} and delivered {@code
 * T_idx+1}; the projection's {@code apply} rejected only <em>non-monotonic</em> points, not GAPS,
 * so it <b>silently folded {@code T_idx+1} across the skipped {@code (T', T_idx]}</b> and advanced
 * its tip in lockstep with the index. At shutdown {@code accounting.tip() == index.tip()}, so the
 * {@code persistAccountingCheckpoint} tip-equality gate passed and pinned a <b>corrupt</b>
 * checkpoint (missing every skipped block's per-pool counts / fees / pots / σ), restored
 * permanently next start.
 *
 * <p>The fix is belt-and-suspenders: (1) a contiguity guard in {@link LedgerAccountingProjection}
 * refuses a non-contiguous forward block and FREEZES the projection (degraded) instead of silently
 * folding it, and (2) the catch-up wiring marks a short catch-up degraded directly; a degraded
 * projection is never checkpointed. Pinned end-to-end through the real wiring ({@link
 * BeanIndexMain#catchUpAccounting} + {@link BeanIndexMain#persistAccountingCheckpoint}) with no
 * network.
 */
final class Regression_accounting_short_catchup_no_corrupt_checkpoint {

  private static final long EPOCH = 100; // synthetic epoch length (slots)
  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;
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

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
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
        Arrays.stream(txs)
            .map(Regression_accounting_short_catchup_no_corrupt_checkpoint::btx)
            .toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 6, 0, POOL_A);
  }

  // The settled store holds only the epoch-0 block (T_imm); the index is persisted at a later block
  // (T_idx) — the ~5-epoch lag of a periodically-refreshed rocksdb store.
  private final IngestBlock settled =
      block(10, 0xA1, 0, produce(0xA1, 0x11, 100L), produce(0xA2, 0x22, 200L));
  private final IngestBlock idxTip =
      block(500, 0xB1, 7); // T_idx: blockNo 7 (blocks 1..6 unsettled)
  // The FIRST block the live follow would deliver after resuming from index.tip() == T_idx.
  private final IngestBlock liveNext = block(510, 0xB2, 8, produce(0xB2, 0x33, 999L));

  private static void registerPoolAndDelegations(LedgerState ls) {
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x11), key(0x22)),
            List.of(),
            List.of(
                new PoolRegistration(
                    POOL_A,
                    filled(32, 0xBA),
                    new PoolParameters(
                        1_000L, 340L, Ratio.of(1, 50), key(0x91), List.of(key(0x77))))),
            List.of()));
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(key(0x11), POOL_A), new PoolDelegation(key(0x22), POOL_A)),
            List.of(),
            List.of(),
            List.of(),
            List.of()));
  }

  private static LedgerAccountingProjection genesisSeeded() {
    LedgerState ls = new LedgerState();
    registerPoolAndDelegations(ls);
    GenesisAccounting.seed(
        ls,
        GenesisAccounting.parseShelley(SHELLEY_JSON),
        GenesisAccounting.parseByronTotalLovelace(BYRON_JSON));
    return new LedgerAccountingProjection(
        ls, EPOCH_OF, MAX_SUPPLY, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, 20L, EPOCH);
  }

  private Map<String, String> opts(Path rocksDir, Path shelley, Path byron) {
    return Map.of(
        "--backend", "rocksdb",
        "--rocksdb-dir", rocksDir.toString(),
        "--shelley-genesis", shelley.toString(),
        "--byron-genesis", byron.toString());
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

  // ---- real path: a short stage-1 catch-up freezes accounting; no corrupt checkpoint ----------

  @Test
  void aShortCatchUpFreezesAccountingSoTheLiveGapBlockIsNotSilentlyFolded() throws Exception {
    Path shelley = Files.writeString(dir.resolve("shelley-genesis.json"), SHELLEY_JSON);
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path rocksDir = dir.resolve("rocksdb");
    Path projectionsDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    Map<String, String> opts = opts(rocksDir, shelley, byron);
    IndexPoint tImm = settled.point();

    try (SettledBlockReader db = settledReader(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      // Settled store holds ONLY the epoch-0 block (the periodic build lagged): T_imm.
      ImmutableDbBackfill.BlockDecoder decoder =
          sb -> sb.blockNumber() == 0 ? Optional.of(settled) : Optional.empty();

      // Persist the index at T_idx (as a prior live-follow run would have), WITHOUT feeding
      // accounting — the index is ahead of the settled store.
      IndexIngestor seeder = new IndexIngestor(backend.liveIndex());
      seeder.ingestBackfill(settled);
      seeder.ingestBackfill(idxTip);
      seeder.finishBackfill();
      assertEquals(idxTip.point(), backend.liveIndex().tip().orElseThrow(), "index at T_idx");

      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());
      LedgerAccountingProjection accounting = projections.accounting();

      // No relay (source == null): stage 1 folds the settled store to T_imm and stops — SHORT of
      // T_idx. The wiring must now FREEZE the projection (belt), not leave it live.
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), projections, decoder, null);

      assertTrue(accounting.isDegraded(), "a short catch-up freezes the accounting projection");
      assertEquals(
          tImm, accounting.tip().orElseThrow(), "accounting sits at the settled tip T_imm");

      // The live follow now resumes from index.tip() == T_idx and delivers T_idx+1 (blockNo 8) onto
      // a projection whose tip is T_imm (blockNo 0). BEFORE the fix this silently folded, skipping
      // blocks 1..7 and advancing the tip in lockstep with the index. It must be DROPPED now.
      accounting.apply(liveNext);
      assertEquals(
          tImm, accounting.tip().orElseThrow(), "the non-contiguous live block was NOT folded");
      assertEquals(
          0L, accounting.utxoStakeOf(key(0x33)), "the skipped block's UTxO was not applied");

      // The corrupt-checkpoint gate: even asked to checkpoint at the projection's own (frozen) tip,
      // a degraded projection is NEVER persisted — so no corrupt checkpoint is pinned for restore.
      BeanIndexMain.persistAccountingCheckpoint(projectionsDir, tImm, accounting);
      assertTrue(
          AccountingCheckpointStore.read(projectionsDir).isEmpty(),
          "a degraded projection is never checkpointed (no corrupt checkpoint written)");
    }
  }

  // ---- pure contiguity guard (second line of defence, no wiring) ------------------------------

  @Test
  void theApplyTimeContiguityGuardAlonePreventsTheCorruptCheckpoint() throws Exception {
    Path projectionsDir = dir.resolve("projections");
    IndexPoint tImm = settled.point();

    // A projection folded to T_imm WITHOUT the wiring's belt mark — proving the apply-time guard is
    // an independent safeguard. (settled is blockNo 0; the live gap block is blockNo 8.)
    LedgerAccountingProjection accounting = genesisSeeded();
    accounting.apply(settled);
    assertFalse(accounting.isDegraded(), "healthy after a clean fold to T_imm");
    assertEquals(tImm, accounting.tip().orElseThrow(), "at T_imm");

    // The gap block the live follow would deliver: the guard degrades + drops it (does not fold).
    accounting.apply(liveNext);
    assertTrue(accounting.isDegraded(), "the contiguity guard froze the projection");
    assertEquals(tImm, accounting.tip().orElseThrow(), "the gap block was rejected, tip unchanged");

    // And the degraded gate blocks a checkpoint even at the matching (frozen) tip.
    BeanIndexMain.persistAccountingCheckpoint(projectionsDir, tImm, accounting);
    assertTrue(
        AccountingCheckpointStore.read(projectionsDir).isEmpty(),
        "no checkpoint from a degraded projection");
  }

  // ---- BUG-2: a lagging relay times out through the wiring instead of wedging startup ---------

  @Test
  @Timeout(30)
  void aStuckRelayTimesOutThroughTheWiringAndDegradesWithoutWedgingStartup() throws Exception {
    Path shelley = Files.writeString(dir.resolve("shelley-genesis.json"), SHELLEY_JSON);
    Path byron = Files.writeString(dir.resolve("byron-genesis.json"), BYRON_JSON);
    Path rocksDir = dir.resolve("rocksdb");
    Path projectionsDir = rocksDir.resolve(RocksDbBackendFactory.PROJECTIONS_DIR);
    IndexPoint tImm = settled.point();
    Map<String, String> opts = new HashMap<>(opts(rocksDir, shelley, byron));
    opts.put("--relay-catchup-timeout-sec", "1"); // a lagging relay must not wedge startup

    try (SettledBlockReader db = settledReader(dir.resolve("imm.dat"));
        IndexBackend backend = new RocksDbBackendFactory().open(opts)) {
      ImmutableDbBackfill.BlockDecoder decoder =
          sb -> sb.blockNumber() == 0 ? Optional.of(settled) : Optional.empty();

      IndexIngestor seeder = new IndexIngestor(backend.liveIndex());
      seeder.ingestBackfill(settled);
      seeder.ingestBackfill(idxTip);
      seeder.finishBackfill();

      BeanIndexMain.RuntimeProjections projections =
          BeanIndexMain.assembleRuntimeProjections(
              opts, new ChainEventBus(), backend.liveIndex(), "preview", backend.projections());
      LedgerAccountingProjection accounting = projections.accounting();

      // A relay whose tip is at/behind T_idx: it blocks forever (as N2nBlockSource does awaiting
      // the
      // peer's next block). The bounded stage-2 fetch must abandon it and RETURN so the servers can
      // start — the whole call is under a 30s test timeout to prove it does not wedge.
      ChainSyncFollower.BlockSource stuck = (resumeFrom, sink) -> new CountDownLatch(1).await();
      BeanIndexMain.catchUpAccounting(opts, db, backend.liveIndex(), projections, decoder, stuck);

      assertTrue(accounting.isDegraded(), "the timed-out catch-up froze the projection");
      assertEquals(tImm, accounting.tip().orElseThrow(), "accounting serves as-of T_imm");
      assertTrue(
          AccountingCheckpointStore.read(projectionsDir).isEmpty(),
          "NO checkpoint on a timed-out catch-up");
    }
  }
}
