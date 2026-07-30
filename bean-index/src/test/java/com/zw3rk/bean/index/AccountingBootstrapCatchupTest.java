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
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The accounting bootstrap catch-up (§W2c, {@link AccountingBootstrapCatchup}): fold a persisted
 * index's settled history into a freshly genesis-seeded accounting projection so it catches up to
 * the index tip {@code T}, then checkpoint at {@code T}. This is the production {@code
 * --backend=rocksdb} gap — the index is persisted at {@code T} but the accounting projection is
 * seeded afresh each start, so without this fold its provider tip and epoch would lag the index.
 *
 * <p>A two-block synthetic chain crosses one epoch boundary. The injected decoder maps each stored
 * block to its known {@link IngestBlock}, allowing the tests to verify fold counts, exact tip and
 * epoch advancement, checkpoint persistence, and no-op/guard behavior without an external node.
 */
final class AccountingBootstrapCatchupTest {

  private static final long EPOCH = 100; // synthetic epoch length (slots)
  private static final byte[] POOL_A = filled(28, 0xAA);

  @TempDir Path dir;

  // ---- fixtures -------------------------------------------------------------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo, byte[] issuer) {
    return new IngestBlock(
        new IndexPoint(slot, filled(32, hashByte)), blockNo, List.of(), 6, 0, issuer);
  }

  /** The two-block chain advances from epoch 0 across the epoch-1 boundary. */
  private static List<IngestBlock> chain() {
    return List.of(block(10, 0xA1, 0, POOL_A), block(120, 0xB1, 1, POOL_A));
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

  /** A fresh provider-backed accounting projection seeded at epoch 0. */
  private static LedgerAccountingProjection genesisSeeded() {
    return AccountingProviderTestFixture.accounting(EPOCH);
  }

  // ---- positive: catch up + checkpoint -------------------------------------------------------

  @Test
  void catchesGenesisSeededAccountingUpToTheIndexTipAndCheckpoints() throws Exception {
    List<IngestBlock> chain = chain();
    IndexPoint tip = chain.get(1).point(); // T — the persisted index tip
    Path checkpointDir = dir.resolve("projections");

    try (SettledBlockReader db = storeOf(dir.resolve("imm.dat"), chain)) {
      LedgerAccountingProjection accounting = genesisSeeded();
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

      // A checkpoint was written at T so the next restart restores instantly (checkpoint path).
      assertTrue(result.checkpoint().isPresent(), "a checkpoint is written at the index tip");
      assertEquals(tip, result.checkpoint().orElseThrow().tip(), "checkpoint tip == index tip");
      Optional<AccountingCheckpointStore.Loaded> loaded =
          AccountingCheckpointStore.read(checkpointDir);
      assertTrue(loaded.isPresent(), "the checkpoint reads back from disk");
      assertEquals(tip, loaded.orElseThrow().tip(), "persisted checkpoint tip == T");
      LedgerAccountingProjection restored =
          AccountingProviderTestFixture.restored(
              loaded.orElseThrow().providerCheckpoint().orElseThrow(), EPOCH);
      assertEquals(1L, restored.currentEpoch(), "the checkpoint captured the caught-up epoch");
      assertEquals(tip, restored.tip().orElseThrow(), "the checkpoint captured the exact tip");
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
      LedgerAccountingProjection accounting = LedgerAccountingProjection.unavailable();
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
    return List.of(block(10, 0xA1, 5, POOL_A), block(120, 0xB1, 6, POOL_A));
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
      LedgerAccountingProjection seed = genesisSeeded();
      for (int blockNo = 0; blockNo < 5; blockNo++) {
        seed.apply(block(5L + blockNo, 0x80 + blockNo, blockNo, POOL_A));
      }
      LedgerAccountingProjection accounting =
          AccountingProviderTestFixture.restored(seed.checkpoint(), EPOCH);
      // resumeAfter is the exact restored provider frontier: the guard is scoped to the genesis
      // (null) path, so a truncated store that holds the post-snapshot tail is legitimate.
      IndexPoint resumeAfter = accounting.tip().orElseThrow();
      assertEquals(4L, seed.state().frontier().blockNo().orElseThrow());

      AccountingBootstrapCatchup.Result result =
          AccountingBootstrapCatchup.run(
              db, accounting, decoderByNumber(chain), tip, resumeAfter, checkpointDir);

      assertFalse(result.truncatedSettledStore(), "resumeAfter != null ⇒ guard not applicable");
      assertFalse(accounting.isDegraded(), "the snapshot-seed path is trusted, not degraded");
      assertTrue(result.folded() > 0, "the store's tail folded normally");
    }
  }
}
