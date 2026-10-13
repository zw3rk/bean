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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A trusted deep re-anchor re-derives the live UTxO from the local chain. The re-fold must apply
 * every certified endorsement-block closure again: the UTxO is the fold of ALL adopted block
 * transactions (cardano-ledger a8202cd7f3, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledgers.hs}, the LEDGERS fold; the Leios
 * work-reuse set is bean-only, with no upstream counterpart). The reuse set is a property of the
 * APPLIED chain, so it must unwind with the UTxO reset; otherwise the re-fold treats the closure as
 * already applied and drops it.
 */
final class DeepReanchorEbReuseTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Records the closure each 3-arg apply received and forgets applied closures on rollback. */
  private static final class Recording implements BlockSink {
    final List<Integer> closureSizes = new ArrayList<>();
    LedgerPoint at;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      at = point;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> closure) {
      closureSizes.add(closure.size());
      at = point;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      at = point;
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.ofNullable(at);
    }
  }

  private static ChainDbReorgExecutor.DeepReanchorGuard guard(
      SnapshotUtxoLsm lsm, Recording raw, EbFoldingBlockSink folded, ChainDb db, LedgerPoint base) {
    return FollowStage.deepReanchorGuard(lsm, raw, folded, folded, db, base);
  }

  /** Live fold of an announced + certified EB, then a deep re-anchor: the closure folds again. */
  @Test
  void deepReanchorRefoldsACertifiedClosureStillInTheReuseWindow(@TempDir Path dir)
      throws Exception {
    List<byte[]> closure = List.of(new byte[] {1, 2}, new byte[] {3});
    Recording rec = new Recording();
    EbFoldingBlockSink folded =
        new EbFoldingBlockSink(
            rec, (slot, ebHash) -> slot == 100 ? Optional.of(closure) : Optional.empty());
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    folded.applyBlock(new LedgerPoint(100, announcer.headerHash()), announcer.block());
    folded.applyBlock(new LedgerPoint(111, certRb.headerHash()), certRb.block());
    assertEquals(List.of(2), rec.closureSizes, "live fold applied the whole closure once");

    LedgerPoint base = new LedgerPoint(50, filled(32, 0x50));
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
        RawUtxoStore baseStore =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      db.addBlock(
          new ChainDb.Block(
              1, 100, announcer.headerHash(), new byte[0], new byte[] {1}, announcer.block()));
      db.addBlock(
          new ChainDb.Block(
              2, 111, certRb.headerHash(), announcer.headerHash(), new byte[] {2}, certRb.block()));
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, baseStore, overlay, base, 16, 8, null);

      boolean rederived = guard(lsm, rec, folded, db, base).rederiveIfBelowFrontier(base, 200L);

      assertTrue(rederived);
      assertEquals(
          List.of(2, 2),
          rec.closureSizes,
          "the re-fold must apply the closure again, not drop it as already applied");
    }
  }

  /** The valid neighbour: a chain with no certified closure re-folds without a closure apply. */
  @Test
  void deepReanchorOfAChainWithoutClosuresAppliesNoClosure(@TempDir Path dir) throws Exception {
    Recording rec = new Recording();
    EbFoldingBlockSink folded = new EbFoldingBlockSink(rec, (slot, ebHash) -> Optional.empty());
    SyntheticLeiosBlocks.Built plain =
        SyntheticLeiosBlocks.v2Block(1, 100, filled(32, 1), null, false, null, List.of());
    LedgerPoint base = new LedgerPoint(50, filled(32, 0x50));
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
        RawUtxoStore baseStore =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      db.addBlock(
          new ChainDb.Block(
              1, 100, plain.headerHash(), new byte[0], new byte[] {1}, plain.block()));
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, baseStore, overlay, base, 16, 8, null);

      assertTrue(guard(lsm, rec, folded, db, base).rederiveIfBelowFrontier(base, 200L));
      assertEquals(List.of(), rec.closureSizes);
      assertEquals(100L, rec.at.slot(), "the plain block was re-folded");
    }
  }

  /**
   * The re-derive unwinds the reuse set to the base, but the shared certificate verifier's seat
   * evidence stays at the reorg ancestor: certificates in blocks (base, ancestor] remain on the
   * canonical chain, and the replay cannot re-record them (the observation memo answers without
   * calling the verifier). The evidence is bean-only network state (no upstream counterpart).
   */
  @Test
  void deepReanchorKeepsCertEvidenceOfBlocksUpToTheAncestor(@TempDir Path dir) throws Exception {
    List<byte[]> closure = List.of(new byte[] {1, 2}, new byte[] {3});
    Recording rec = new Recording();
    List<Long> verifierRollbacks = new ArrayList<>();
    EbFoldingBlockSink folded =
        new EbFoldingBlockSink(
            rec, (slot, ebHash) -> slot == 100 ? Optional.of(closure) : Optional.empty());
    folded.setCertVerifier(
        new EbFoldingBlockSink.CertVerifier() {
          @Override
          public EbFoldingBlockSink.CertVerdict verify(byte[] c, byte[] p) {
            return EbFoldingBlockSink.CertVerdict.VALID;
          }

          @Override
          public void rollbackTo(long slot) {
            verifierRollbacks.add(slot);
          }
        });
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    folded.applyBlock(new LedgerPoint(100, announcer.headerHash()), announcer.block());
    folded.applyBlock(new LedgerPoint(111, certRb.headerHash()), certRb.block());
    LedgerPoint base = new LedgerPoint(50, filled(32, 0x50));
    LedgerPoint ancestor = new LedgerPoint(111, certRb.headerHash());
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
        RawUtxoStore baseStore =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      db.addBlock(
          new ChainDb.Block(
              1, 100, announcer.headerHash(), new byte[0], new byte[] {1}, announcer.block()));
      db.addBlock(
          new ChainDb.Block(
              2, 111, certRb.headerHash(), announcer.headerHash(), new byte[] {2}, certRb.block()));
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, baseStore, overlay, base, 16, 8, null);

      assertTrue(guard(lsm, rec, folded, db, base).rederiveIfBelowFrontier(ancestor, 200L));

      assertEquals(
          List.of(),
          verifierRollbacks.stream().filter(s -> s < ancestor.slot()).toList(),
          "evidence for certificates at or below the ancestor must survive the re-derive");
      assertEquals(List.of(2, 2), rec.closureSizes, "the closure still re-folds");
    }
  }
}
