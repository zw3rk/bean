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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import java.util.List;
import java.util.Optional;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The accounting bootstrap catch-up (§W2c, {@link AccountingBootstrapCatchup}): fold a persisted
 * index's settled history into a freshly genesis-seeded accounting projection so it catches up to
 * the index tip {@code T}, then checkpoint at {@code T}. This is the production {@code
 * --backend=rocksdb} gap — the index is persisted at {@code T} but the accounting projection is
 * seeded afresh each start, so without this fold σ / ada-pots / rewards would stay stubbed.
 *
 * <p>Synthetic ground truth (CLAUDE.md): a small, hand-computable chain — pool A with delegators D1
 * (100) and D2 (200), a block that crosses the epoch boundary — so the caught-up σ (= 300) and the
 * reward tick (reserves drop) are known by construction, without any external oracle. The decoder
 * is injected, so the store's block bytes are irrelevant; each stored block maps to a known {@link
 * IngestBlock}.
 */
final class AccountingBootstrapCatchupTest {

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

  // ---- fixtures (mirroring FromGenesisAccountingWiringTest) -----------------------------------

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

  private static IngestBlock block(
      long slot, int hashByte, long blockNo, byte[] issuer, Transaction... txs) {
    List<ConwayBlockBody.BlockTransaction> bts =
        Arrays.stream(txs).map(AccountingBootstrapCatchupTest::btx).toList();
    return new IngestBlock(new IndexPoint(slot, filled(32, hashByte)), blockNo, bts, 6, 0, issuer);
  }

  /**
   * The two-block hand-computable chain: epoch-0 delegations, then an epoch-1 boundary crossing.
   */
  private static List<IngestBlock> chain() {
    return List.of(
        block(10, 0xA1, 0, POOL_A, produce(0xA1, 0x11, 100L), produce(0xA2, 0x22, 200L)),
        block(120, 0xB1, 1, POOL_A));
  }

  /** Append the chain to a settled store; the injected decoder maps each block back by number. */
  private static SettledBlockReader storeOf(Path file, List<IngestBlock> chain) {
    try (ImmutableDb db = new ImmutableDb(file)) {
      for (IngestBlock b : chain) {
        db.append(b.blockNo(), b.point().slot(), b.point().hash(), new byte[] {1}, new byte[] {2});
      }
    }
    return SettledBlockReader.open(file);
  }

  /** A decoder that returns the pre-built {@link IngestBlock} for each stored block (by number). */
  private static ImmutableDbBackfill.BlockDecoder decoderFor(List<IngestBlock> chain) {
    return sb -> Optional.of(chain.get((int) sb.blockNumber()));
  }

  /** Register pool A and delegate D1/D2 to it (the live cert state the fold would carry). */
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

  /**
   * A fresh accounting projection seeded from genesis, with the pool/delegations pre-registered.
   */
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

  private static long sigmaOf(LedgerAccountingProjection p, byte[] poolId) {
    return p.poolDistributionForEpoch(p.currentEpoch() + 1).orElseThrow().pools().stream()
        .filter(ps -> Arrays.equals(ps.poolId(), poolId))
        .mapToLong(PoolDistribution.PoolStake::totalStake)
        .findFirst()
        .orElse(0L);
  }

  // ---- positive: catch up + checkpoint -------------------------------------------------------

  @Test
  void catchesGenesisSeededAccountingUpToTheIndexTipAndCheckpoints() throws Exception {
    List<IngestBlock> chain = chain();
    IndexPoint tip = chain.get(1).point(); // T — the persisted index tip
    Path checkpointDir = dir.resolve("projections");

    try (SettledBlockReader db = storeOf(dir.resolve("imm.dat"), chain)) {
      LedgerAccountingProjection accounting = genesisSeeded();
      long seedReserves = accounting.pots().orElseThrow().reserves();
      assertEquals(0L, accounting.currentEpoch(), "genesis-seeded at epoch 0");
      assertTrue(accounting.tip().isEmpty(), "no block folded yet");

      AccountingBootstrapCatchup.Result result =
          AccountingBootstrapCatchup.run(
              db,
              accounting,
              decoderFor(chain),
              tip, /* resumeAfter (origin) */
              null,
              checkpointDir);

      assertEquals(2L, result.folded(), "both settled blocks folded into accounting");
      assertEquals(tip, accounting.tip().orElseThrow(), "accounting caught up to the index tip T");
      assertEquals(
          1L, accounting.currentEpoch(), "the boundary crossing ticked accounting to ep 1");
      assertEquals(300L, sigmaOf(accounting, POOL_A), "σ(A) = D1 100 + D2 200 (folded UTxO stake)");
      assertTrue(
          accounting.pots().orElseThrow().reserves() < seedReserves,
          "the reward tick drew monetary expansion from reserves — proof it actually ran");

      // A checkpoint was written at T so the next restart restores instantly (checkpoint path).
      assertTrue(result.checkpoint().isPresent(), "a checkpoint is written at the index tip");
      assertEquals(tip, result.checkpoint().orElseThrow().tip(), "checkpoint tip == index tip");
      Optional<AccountingCheckpointStore.Loaded> loaded =
          AccountingCheckpointStore.read(checkpointDir);
      assertTrue(loaded.isPresent(), "the checkpoint reads back from disk");
      assertEquals(tip, loaded.orElseThrow().tip(), "persisted checkpoint tip == T");
      LedgerState restored = new LedgerState();
      restored.restore(loaded.orElseThrow().snapshot());
      assertEquals(1L, restored.currentEpoch(), "the checkpoint captured the caught-up epoch");
    }
  }

  // ---- negative: already caught up ⇒ no-op ---------------------------------------------------

  @Test
  void alreadyCaughtUpIsANoOp() throws Exception {
    List<IngestBlock> chain = chain();
    IndexPoint tip = chain.get(1).point();
    Path checkpointDir = dir.resolve("projections");

    try (SettledBlockReader db = storeOf(dir.resolve("imm.dat"), chain)) {
      LedgerAccountingProjection accounting = genesisSeeded();
      // Fold the whole chain directly so the projection already sits at T.
      chain.forEach(accounting::apply);
      assertEquals(tip, accounting.tip().orElseThrow(), "pre-condition: already at T");

      AccountingBootstrapCatchup.Result result =
          AccountingBootstrapCatchup.run(
              db, accounting, decoderFor(chain), tip, tip, checkpointDir);

      assertEquals(0L, result.folded(), "no gap to close ⇒ nothing folded");
      assertTrue(result.checkpoint().isEmpty(), "no fold ⇒ no checkpoint written");
      assertTrue(
          AccountingCheckpointStore.read(checkpointDir).isEmpty(), "no checkpoint file created");
      assertEquals(tip, accounting.tip().orElseThrow(), "projection unchanged");
    }
  }

  // ---- negative: unseeded ⇒ stays stubbed ----------------------------------------------------

  @Test
  void unseededProjectionStaysStubbed() throws Exception {
    List<IngestBlock> chain = chain();
    IndexPoint tip = chain.get(1).point();
    Path checkpointDir = dir.resolve("projections");

    try (SettledBlockReader db = storeOf(dir.resolve("imm.dat"), chain)) {
      // No genesis seed ⇒ currentEpoch stays -1: catching up a stubbed projection is meaningless.
      LedgerState ls = new LedgerState();
      registerPoolAndDelegations(ls);
      LedgerAccountingProjection accounting =
          new LedgerAccountingProjection(
              ls, EPOCH_OF, MAX_SUPPLY, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, 20L, EPOCH);
      assertEquals(-1L, accounting.currentEpoch(), "pre-condition: unseeded");

      AccountingBootstrapCatchup.Result result =
          AccountingBootstrapCatchup.run(
              db, accounting, decoderFor(chain), tip, null, checkpointDir);

      assertEquals(0L, result.folded(), "unseeded ⇒ no fold");
      assertTrue(result.checkpoint().isEmpty(), "unseeded ⇒ no checkpoint");
      assertEquals(-1L, accounting.currentEpoch(), "still stubbed (unchanged)");
      assertTrue(accounting.pots().isEmpty(), "no pots without a seed");
      assertTrue(accounting.tip().isEmpty(), "no block folded");
      assertTrue(
          AccountingCheckpointStore.read(checkpointDir).isEmpty(), "no checkpoint file created");
    }
  }

  // ---- negative: empty store (no settled history to fold) ⇒ no-op ----------------------------

  @Test
  void emptyStoreFoldsNothing() throws Exception {
    Path checkpointDir = dir.resolve("projections");
    Path empty = dir.resolve("imm-empty.dat");
    try (ImmutableDb ignored = new ImmutableDb(empty)) {
      // The writable fixture owns creation and closes before the reader borrows the store.
    }
    try (SettledBlockReader db = SettledBlockReader.open(empty)) {
      LedgerAccountingProjection accounting = genesisSeeded();
      IndexPoint bogusTip = new IndexPoint(999, filled(32, 0xEE));

      AccountingBootstrapCatchup.Result result =
          AccountingBootstrapCatchup.run(
              db, accounting, decoderFor(chain()), bogusTip, null, checkpointDir);

      assertEquals(0L, result.folded(), "an empty settled store has nothing to fold");
      assertTrue(result.checkpoint().isEmpty(), "no fold reached T ⇒ no checkpoint");
      assertFalse(accounting.tip().isPresent(), "projection stays at the seed (no block folded)");
    }
  }

  // ---- #41: a truncated settled store (no genesis) must not be silently mis-folded ------------

  /** A two-block chain whose first block is ABOVE genesis (block 5) — a truncated settled store. */
  private static List<IngestBlock> truncatedChain() {
    return List.of(
        block(10, 0xA1, 5, POOL_A, produce(0xA1, 0x11, 100L), produce(0xA2, 0x22, 200L)),
        block(120, 0xB1, 6, POOL_A));
  }

  /** A decoder that maps a stored block back by its (possibly non-zero-based) block number. */
  private static ImmutableDbBackfill.BlockDecoder decoderByNumber(List<IngestBlock> chain) {
    return sb -> chain.stream().filter(b -> b.blockNo() == sb.blockNumber()).findFirst();
  }

  @Test
  void truncatedSettledStoreWithoutGenesisIsGuardedNotMisFolded() throws Exception {
    List<IngestBlock> chain = truncatedChain();
    IndexPoint tip = chain.get(1).point();
    Path checkpointDir = dir.resolve("projections");

    try (SettledBlockReader db = storeOf(dir.resolve("imm-trunc.dat"), chain)) {
      assertFalse(
          db.first().orElseThrow().blockNumber() == 0,
          "pre-condition: settled store starts above genesis (truncated)");
      LedgerAccountingProjection accounting = genesisSeeded();
      assertEquals(0L, accounting.currentEpoch(), "genesis-seeded at epoch 0");

      // resumeAfter == null (genesis seed): folding a store that omits the pre-store prefix would
      // silently start mid-chain into an epoch-0 seed. The guard must refuse and degrade instead.
      AccountingBootstrapCatchup.Result result =
          AccountingBootstrapCatchup.run(
              db, accounting, decoderByNumber(chain), tip, null, checkpointDir);

      assertTrue(result.truncatedSettledStore(), "the truncated-store guard tripped (#41)");
      assertEquals(
          0L, result.folded(), "nothing folded — refused to mis-fold across the prefix gap");
      assertTrue(result.checkpoint().isEmpty(), "no checkpoint on the guard");
      assertTrue(accounting.isDegraded(), "the projection is degraded, not silently mis-folded");
      assertEquals(0L, accounting.currentEpoch(), "still at the genesis seed (unchanged)");
      assertTrue(accounting.tip().isEmpty(), "no block folded");
      assertTrue(
          AccountingCheckpointStore.read(checkpointDir).isEmpty(), "no checkpoint file created");
    }
  }

  @Test
  void aTruncatedStoreWithASnapshotSeedIsNotGuarded() throws Exception {
    List<IngestBlock> chain = truncatedChain();
    IndexPoint tip = chain.get(1).point();
    Path checkpointDir = dir.resolve("projections");

    try (SettledBlockReader db = storeOf(dir.resolve("imm-trunc2.dat"), chain)) {
      LedgerAccountingProjection accounting = genesisSeeded();
      // resumeAfter != null models a snapshot seed: the guard is scoped to the genesis (null) path,
      // so a truncated store that holds the post-seed tail is legitimate and must NOT trip it.
      IndexPoint resumeAfter = new IndexPoint(0L, filled(32, 0x00));

      AccountingBootstrapCatchup.Result result =
          AccountingBootstrapCatchup.run(
              db, accounting, decoderByNumber(chain), tip, resumeAfter, checkpointDir);

      assertFalse(result.truncatedSettledStore(), "resumeAfter != null ⇒ guard not applicable");
      assertFalse(accounting.isDegraded(), "the snapshot-seed path is trusted, not degraded");
      assertTrue(result.folded() > 0, "the store's tail folded normally");
    }
  }
}
