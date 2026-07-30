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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.AccountingBootstrapCatchup;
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
 * Regression for task&nbsp;#73 — the from-genesis ledger-accounting checkpoint re-fold. Before the
 * fix, a mainnet from-genesis index (no Mithril snapshot) persisted <b>no</b> accounting checkpoint
 * that a boundary-crossing restart could restore, so <em>every</em> restart re-seeded from genesis
 * and re-folded all ~13.58M settled ImmutableDB blocks (~65&nbsp;min). The fix persists the FULL
 * from-genesis state (σ / pots / cert state + the complete live incremental stake + the
 * projection's monotone accumulators) and, on restart, restores it and folds <b>only the settled
 * delta</b> — across any number of epoch boundaries — never from genesis.
 *
 * <p>Synthetic ground truth (CLAUDE.md — no oracle): a hand-built chain whose delta both crosses an
 * epoch boundary AND spends a <em>pre-checkpoint</em> output, so a restore that dropped the
 * per-output incremental-stake index (the pre-#73 checkpoint) would leave the spend a no-op and
 * DRIFT the σ mark frozen at the boundary. The test asserts:
 *
 * <ol>
 *   <li>the restore + delta-fold reproduces a continuous fold <b>byte-exactly</b> (currentEpoch,
 *       pots, per-credential UTxO stake, σ, lifetime accumulators, in-progress tx count, the
 *       per-output incremental-stake index);
 *   <li>only the delta block is folded on restore — <b>not</b> the whole chain from genesis;
 *   <li>the old behaviour (an incomplete, σ/pots-only checkpoint whose stake is not restored)
 *       genuinely DRIFTS — the same restore-and-delta then disagrees with the continuous fold.
 * </ol>
 */
final class Regression_73_from_genesis_accounting_checkpoint_delta {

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

  // ---- fixtures --------------------------------------------------------------------------------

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

  /** A no-input tx producing one stake-bearing output ({@code txByte#0}). */
  private static Transaction produce(int txByte, int stakeByte, long coin) {
    return new Transaction(
        filled(32, txByte),
        List.of(),
        List.of(new Transaction.Output(baseAddress(stakeByte), Transaction.Value.ada(coin))),
        0L);
  }

  /** A tx that SPENDS {@code inputTxByte#0} and produces one new stake-bearing output. */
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
            .map(Regression_73_from_genesis_accounting_checkpoint_delta::btx)
            .toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 6, 0, POOL_A);
  }

  /**
   * The chain: block0 (produce 0x11=100) + block1 (produce 0x22=200) settle in epoch 0 — the
   * checkpoint is taken after them at block1. block2, in epoch 1 (crossing the 0→1 boundary),
   * SPENDS txA (0x11's output) and produces 0x33=50. So the σ mark frozen at the boundary must
   * reflect the pre-boundary UTxO stake (0x11=100, 0x22=200), which only a complete restored
   * incremental stake supplies; and the spend of the pre-checkpoint output must decrement 0x11 — a
   * no-op without the restored per-output index.
   */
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

  /** A comparable capture of the whole served accounting state — the byte-equality yardstick. */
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
    // The per-output incremental-stake index (the exact structure the delta fold must reproduce).
    // Transaction.Input + StakeRef (via Credential) both have content-based equals, so a direct map
    // compare is byte-exact.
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

  // ---- the regression --------------------------------------------------------------------------

  @Test
  void restoresACompleteCheckpointAndFoldsOnlyTheDeltaAcrossABoundary() throws Exception {
    List<IngestBlock> chain = chain();
    IndexPoint cpTip = chain.get(1).point(); // checkpoint after block1 (epoch 0)
    IndexPoint tip = chain.get(2).point(); // the settled tip (epoch 1)
    Path checkpointDir = dir.resolve("projections");

    try (SettledBlockReader db = storeOf(dir.resolve("imm.dat"), chain)) {
      // (Oracle) a single continuous from-genesis fold of the whole chain.
      LedgerAccountingProjection oracle = genesisSeeded();
      chain.forEach(oracle::apply);
      assertEquals(1L, oracle.currentEpoch(), "oracle crossed into epoch 1");
      assertEquals(0L, oracle.utxoStakeOf(key(0x11)), "oracle: 0x11 spent in the delta");
      assertEquals(200L, oracle.utxoStakeOf(key(0x22)), "oracle: 0x22 survives");
      assertEquals(
          300L,
          sigma(oracle, oracle.currentEpoch() + 1),
          "oracle: the σ mark froze the pre-boundary UTxO stake (0x11 100 + 0x22 200)");

      // (Prior run) fold from genesis up to the checkpoint tip and write a COMPLETE checkpoint.
      LedgerAccountingProjection prior = genesisSeeded();
      AccountingBootstrapCatchup.Result folded =
          AccountingBootstrapCatchup.run(
              db,
              prior,
              decoderFor(chain),
              cpTip,
              null,
              checkpointDir, /* captureCompleteStake */
              true);
      assertEquals(2L, folded.folded(), "the prior run folded genesis→cpTip (block0+block1)");
      assertTrue(folded.checkpoint().isPresent(), "a checkpoint was written at cpTip");
      AccountingCheckpointStore.Loaded loaded =
          AccountingCheckpointStore.read(checkpointDir).orElseThrow();
      assertTrue(
          loaded.hasCompleteStake(), "the from-genesis checkpoint carries the complete stake");

      // (Restart) restore the complete checkpoint into a FRESH projection and fold only the delta.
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
   * The same restore-and-delta with the pre-#73 (incomplete) checkpoint genuinely DRIFTS: without
   * the restored per-output index the delta's spend of a pre-checkpoint output is a no-op, so the σ
   * mark and the live UTxO stake disagree with a continuous fold. This is what the fix eliminates.
   */
  @Test
  void theOldIncompleteCheckpointWouldDrift() throws Exception {
    List<IngestBlock> chain = chain();
    IndexPoint cpTip = chain.get(1).point();
    IndexPoint tip = chain.get(2).point();
    Path checkpointDir = dir.resolve("projections-v1");

    try (SettledBlockReader db = storeOf(dir.resolve("imm-v1.dat"), chain)) {
      LedgerAccountingProjection oracle = genesisSeeded();
      chain.forEach(oracle::apply);

      // Prior run writes the pre-#73 σ/pots-only checkpoint (NO incremental stake, complete=false).
      LedgerAccountingProjection prior = genesisSeeded();
      AccountingBootstrapCatchup.run(
          db,
          prior,
          decoderFor(chain),
          cpTip,
          null,
          checkpointDir, /* captureCompleteStake */
          false);
      AccountingCheckpointStore.Loaded loaded =
          AccountingCheckpointStore.read(checkpointDir).orElseThrow();
      assertFalse(loaded.hasCompleteStake(), "the pre-#73 checkpoint carries no complete stake");

      LedgerAccountingProjection restart = restoreFrom(loaded, cpTip);
      AccountingBootstrapCatchup.run(
          db, restart, decoderFor(chain), tip, cpTip, checkpointDir, false);

      // The incremental stake was NOT restored (v1 checkpoint), so the boundary froze an EMPTY σ
      // mark
      // and 0x22 is undercounted — the exact drift the complete-state checkpoint (task #73) fixes.
      assertEquals(200L, oracle.utxoStakeOf(key(0x22)), "oracle: 0x22 = 200");
      assertEquals(
          0L, restart.utxoStakeOf(key(0x22)), "old behaviour: 0x22 lost (stake not restored)");
      assertEquals(
          0L,
          sigma(restart, restart.currentEpoch() + 1),
          "old behaviour: σ mark froze from the empty (un-restored) incremental stake");
      assertNotEquals(
          stateOf(oracle),
          stateOf(restart),
          "the incomplete checkpoint drifts vs a continuous fold");
    }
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
}
