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

import com.zw3rk.bean.index.AccountingBootstrapCatchup;
import com.zw3rk.bean.index.BeanIndexMain;
import com.zw3rk.bean.index.GenesisAccounting;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.backend.AccountingCheckpointStore;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for task&nbsp;#81 — a bean-index restart re-folds accounting FROM GENESIS even though
 * #73 added the complete (v2) checkpoint. The gap #73 <b>left open</b>: the from-genesis bootstrap
 * fold wrote one complete checkpoint, but the <em>periodic + shutdown</em> write ({@link
 * BeanIndexMain#persistAccountingCheckpoint}) hard-coded the incomplete (v1) {@code
 * AccountingCheckpointStore.write(dir, tip, snapshot)} form — so the first live-follow checkpoint
 * (within ~60&nbsp;s) OVERWROTE the complete checkpoint with an incomplete one. On the next restart
 * a lagging, boundary-crossing incomplete checkpoint is unusable → the wiring falls back to the
 * full genesis re-fold (~90&nbsp;min on mainnet). The same downgrade re-appears after a DIVERGED
 * relay catch-up hands off to the live follow (no bootstrap checkpoint is written), whose first
 * periodic write was likewise incomplete.
 *
 * <p>The fix makes {@code persistAccountingCheckpoint} write a COMPLETE (v2) checkpoint whenever
 * the projection holds the complete from-genesis incremental stake ({@link
 * LedgerAccountingProjection#holdsCompleteStake()}), so every periodic/shutdown checkpoint stays
 * restorable across boundaries.
 *
 * <p>Synthetic ground truth (CLAUDE.md — no oracle): the same hand-built boundary-crossing chain
 * the #73 regression uses, but the checkpoint is taken through the <em>periodic/shutdown</em> write
 * path. A restore + delta-fold must reproduce a continuous from-genesis fold byte-exactly.
 */
final class Regression_81_periodic_checkpoint_preserves_complete_stake {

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

  // ---- fixtures (mirroring Regression_73) ------------------------------------------------------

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

  private static Transaction spend(int txByte, int inputTxByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(new Transaction.Input(filled(32, inputTxByte), 0L)),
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
            .map(Regression_81_periodic_checkpoint_preserves_complete_stake::btx)
            .toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 6, 0, POOL_A);
  }

  /** block0 + block1 settle in epoch 0; block2 (epoch 1) crosses the boundary and spends txA. */
  private static List<IngestBlock> chain() {
    return List.of(
        block(10, 0xA1, 0, produce(0xA1, 0x11, 100L)),
        block(20, 0xB1, 1, produce(0xB1, 0x22, 200L)),
        block(120, 0xC1, 2, spend(0xC1, 0xA1, 0x33, 50L)));
  }

  private static SettledBlockReader storeOf(Path file, List<IngestBlock> chain) {
    try (ImmutableDb db = new ImmutableDb(file)) {
      for (IngestBlock b : chain) {
        db.append(b.blockNo(), b.point().slot(), b.point().hash(), new byte[] {1}, new byte[] {2});
      }
    }
    return SettledBlockReader.open(file);
  }

  private static ImmutableDbBackfill.BlockDecoder decoderFor(List<IngestBlock> chain) {
    return sb -> Optional.of(chain.get((int) sb.blockNumber()));
  }

  private static void registerPoolAndDelegations(LedgerState ls) {
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(),
            List.of(key(0x11), key(0x22), key(0x33)),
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
            List.of(
                new PoolDelegation(key(0x11), POOL_A),
                new PoolDelegation(key(0x22), POOL_A),
                new PoolDelegation(key(0x33), POOL_A)),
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

  private static Map<String, Object> stateOf(LedgerAccountingProjection p) {
    Map<String, Object> s = new LinkedHashMap<>();
    s.put("epoch", p.currentEpoch());
    s.put("pots", p.pots().orElseThrow());
    s.put("txThisEpoch", p.currentEpochTxCount());
    s.put("lifetimeBlocks", p.lifetimeBlocks());
    s.put("lifetimeRewards", p.lifetimePoolRewards());
    for (int b : new int[] {0x11, 0x22, 0x33}) {
      s.put("utxo:" + b, p.utxoStakeOf(key(b)));
      s.put("reward:" + b, p.rewardBalanceOf(key(b)));
    }
    s.put("sigma:cur", sigma(p, p.currentEpoch()));
    s.put("sigma:next", sigma(p, p.currentEpoch() + 1));
    s.put("incrementalIndex", new LinkedHashMap<>(p.ledger().incrementalStakeIndex()));
    return s;
  }

  private static long sigma(LedgerAccountingProjection p, long epoch) {
    return p.poolDistributionForEpoch(epoch)
        .map(
            pd ->
                pd.pools().stream()
                    .filter(ps -> Arrays.equals(ps.poolId(), POOL_A))
                    .mapToLong(PoolDistribution.PoolStake::totalStake)
                    .findFirst()
                    .orElse(0L))
        .orElse(0L);
  }

  /** Rebuild a fresh projection from a loaded checkpoint (the wiring the restart path performs). */
  private static LedgerAccountingProjection restoreFrom(
      AccountingCheckpointStore.Loaded loaded, IndexPoint cpTip) {
    LedgerState ls = new LedgerState();
    ls.restore(loaded.snapshot());
    loaded
        .liveStake()
        .filter(AccountingCheckpointStore.LiveStake::complete)
        .ifPresent(s -> ls.restoreIncrementalStake(s.byCredential(), s.index()));
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(
            ls, EPOCH_OF, MAX_SUPPLY, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, 20L, EPOCH);
    p.positionAtRestoredCheckpoint(cpTip);
    AccountingCheckpointStore.Accumulators a = loaded.accumulators();
    p.restoreAccumulators(a.txThisEpoch(), a.lifetimeBlocks(), a.lifetimePoolRewards());
    return p;
  }

  // ---- the regression --------------------------------------------------------------------------

  /**
   * The core #81 gap: a genesis-seeded projection that holds the complete incremental stake, when
   * checkpointed through the <em>periodic/shutdown</em> path, must persist a COMPLETE (v2)
   * checkpoint — not the incomplete (v1) one the pre-#81 write hard-coded.
   */
  @Test
  void periodicCheckpointFromAGenesisProjectionCarriesTheCompleteStake() throws Exception {
    List<IngestBlock> chain = chain();
    IndexPoint cpTip = chain.get(1).point();
    Path checkpointDir = dir.resolve("projections");

    LedgerAccountingProjection accounting = genesisSeeded();
    accounting.apply(chain.get(0));
    accounting.apply(chain.get(1));
    accounting.markHoldsCompleteStake(); // the wiring marks a from-genesis projection complete

    // The periodic / shutdown write path (NOT the bootstrap catch-up).
    BeanIndexMain.persistAccountingCheckpoint(checkpointDir, cpTip, accounting);

    AccountingCheckpointStore.Loaded loaded =
        AccountingCheckpointStore.read(checkpointDir).orElseThrow();
    assertEquals(cpTip, loaded.tip());
    assertTrue(
        loaded.hasCompleteStake(),
        "the periodic/shutdown checkpoint must preserve the complete from-genesis stake (#81)");
  }

  /**
   * Ground-truth equivalence: restoring the periodic/shutdown checkpoint and folding only the
   * settled delta across an epoch boundary reproduces a continuous from-genesis fold byte-exactly —
   * so a restart never re-folds from genesis.
   */
  @Test
  void restoreFromThePeriodicCheckpointFoldsOnlyTheDeltaByteExact() throws Exception {
    List<IngestBlock> chain = chain();
    IndexPoint cpTip = chain.get(1).point();
    IndexPoint tip = chain.get(2).point();
    Path checkpointDir = dir.resolve("projections");

    try (SettledBlockReader db = storeOf(dir.resolve("imm.dat"), chain)) {
      // Oracle: one continuous from-genesis fold of the whole chain.
      LedgerAccountingProjection oracle = genesisSeeded();
      chain.forEach(oracle::apply);
      assertEquals(1L, oracle.currentEpoch(), "oracle crossed into epoch 1");

      // Prior run: fold genesis→cpTip, then checkpoint via the PERIODIC/SHUTDOWN write path.
      LedgerAccountingProjection prior = genesisSeeded();
      prior.apply(chain.get(0));
      prior.apply(chain.get(1));
      prior.markHoldsCompleteStake();
      BeanIndexMain.persistAccountingCheckpoint(checkpointDir, cpTip, prior);
      AccountingCheckpointStore.Loaded loaded =
          AccountingCheckpointStore.read(checkpointDir).orElseThrow();
      assertTrue(loaded.hasCompleteStake(), "periodic checkpoint carries the complete stake (#81)");

      // Restart: restore + fold only the delta (cpTip, tip].
      LedgerAccountingProjection restart = restoreFrom(loaded, cpTip);
      AccountingBootstrapCatchup.Result delta =
          AccountingBootstrapCatchup.run(
              db, restart, decoderFor(chain), tip, cpTip, checkpointDir, true);

      assertEquals(1L, delta.folded(), "ONLY the delta block folded on restart — NOT genesis→tip");
      assertEquals(
          stateOf(oracle), stateOf(restart), "restore + delta == continuous fold (byte-exact)");
    }
  }

  /**
   * The fix must NOT make every periodic write complete: a projection that does NOT hold the
   * complete stake (a snapshot seed, or a v1 restore) still writes the incomplete (v1) checkpoint,
   * so its restore re-derives the incremental stake from the persisted index (unchanged behaviour).
   */
  @Test
  void aProjectionWithoutCompleteStakeStillWritesAnIncompleteCheckpoint() throws Exception {
    List<IngestBlock> chain = chain();
    IndexPoint cpTip = chain.get(1).point();
    Path checkpointDir = dir.resolve("projections-incomplete");

    LedgerAccountingProjection accounting = genesisSeeded();
    accounting.apply(chain.get(0));
    accounting.apply(chain.get(1));
    // Deliberately NOT marked complete (a snapshot-style projection).

    BeanIndexMain.persistAccountingCheckpoint(checkpointDir, cpTip, accounting);

    AccountingCheckpointStore.Loaded loaded =
        AccountingCheckpointStore.read(checkpointDir).orElseThrow();
    assertFalse(
        loaded.hasCompleteStake(),
        "an unmarked projection keeps the snapshot-style (v1) checkpoint (stake re-derived)");
  }
}
