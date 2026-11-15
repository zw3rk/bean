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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.leios.LeiosCertValidationException;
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
 * F5, behaviour around the default certificate enforcement.
 *
 * <ol>
 *   <li><b>Reapply exemption.</b> The deep re-anchor re-derive re-folds the node's own adopted
 *       chain with σ at the tip, where the verifier answers UNVERIFIABLE for an old CertRB.
 *       Upstream's {@code ReapplyVal} skips the certificate check (ouroboros-consensus {@code
 *       1f2984cc} {@code Forker.hs:580-622}); so must the re-derive, or it stops short and is
 *       node-fatal.
 *   <li><b>Structural escape.</b> {@code -Dcardano.bean.leios.cert.structural.enforce=false} must
 *       not let a block that claims {@code leios_certified} but carries no certificate fold its
 *       parent's closure on the header bit: that is F5's original defect. Upstream applies a block
 *       without a certificate as an ordinary Praos block, with no closure ({@code
 *       Forker.hs:625-630}).
 * </ol>
 */
final class Regression_f5_reapply_exemption_and_structural_escape {

  private static final List<byte[]> CLOSURE = List.of(new byte[] {1, 2}, new byte[] {3});
  private static final byte[] EB = filled(32, 0x0E);

  private static final EbFoldingBlockSink.CertVerifier CANNOT_VERIFY =
      (cert, parent) -> EbFoldingBlockSink.CertVerdict.UNVERIFIABLE;

  // ---- reapply exemption: the deep re-anchor re-derive -----------------------------------------

  /**
   * (+) The production re-derive guard ({@link FollowStage#deepReanchorGuard}) re-folds an adopted
   * CertRB whose certificate cannot be verified any more, applies its closure, and leaves the gate
   * enforcing afterwards.
   */
  @Test
  void theDeepReanchorRederiveReappliesAnOldCertRbUnderEnforcement(@TempDir Path dir)
      throws Exception {
    Recording rec = new Recording();
    EbFoldingBlockSink folded = sink(rec);
    Chain c = chain();
    try (Store st = Store.open(dir, c)) {
      boolean rederived =
          FollowStage.deepReanchorGuard(st.lsm, rec, folded, folded, st.db, st.base)
              .rederiveIfBelowFrontier(st.base, 200L);

      assertTrue(rederived, "the re-derive reached the tip");
      assertEquals(List.of(2), rec.closureSizes, "the CertRB's closure was re-folded");
      assertTrue(folded.certEnforceGate().enforcing(), "the reapply scope closed");
    }
    // The same sink still refuses a FRESH application of that CertRB.
    Recording fresh = new Recording();
    EbFoldingBlockSink live = sink(fresh);
    live.applyBlock(new LedgerPoint(100, c.announcer.headerHash()), c.announcer.block());
    assertThrows(
        LeiosCertValidationException.class,
        () -> live.applyBlock(new LedgerPoint(111, c.certRb.headerHash()), c.certRb.block()));
    assertEquals(List.of(), fresh.closureSizes);
  }

  /**
   * (−) Control: the same re-derive WITHOUT the reapply scope judges the old CertRB as fresh,
   * refuses it, and stops short (the partial-re-derive path, node-fatal when armed).
   */
  @Test
  void withoutTheReapplyScopeTheRederiveStopsShortOnTheOldCertRb(@TempDir Path dir)
      throws Exception {
    Recording rec = new Recording();
    EbFoldingBlockSink folded = sink(rec);
    Chain c = chain();
    try (Store st = Store.open(dir, c)) {
      boolean rederived =
          new DeepReanchorRederive(st.lsm, rec, folded::rollbackForRederive, folded, st.db, st.base)
              .rederiveIfBelowFrontier(st.base, 200L);

      assertFalse(rederived, "without the exemption the re-derive cannot reach the tip");
      assertEquals(List.of(), rec.closureSizes, "the closure did not fold");
    }
  }

  // ---- structural escape ------------------------------------------------------------------------

  /**
   * (−) Structural check off (the sink's field default), certificate check on: a block that claims
   * {@code leios_certified} with no certificate segment is refused, and the announced closure never
   * folds.
   */
  @Test
  void theStructuralEscapeDoesNotTurnTheHeaderBitIntoAFoldAuthority() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink = sink(rec);
    sink.setCertStructuralEnforce(false);
    Chain c = chain();
    SyntheticLeiosBlocks.Built noCert =
        SyntheticLeiosBlocks.v2Block(2, 111, c.announcer.headerHash(), null, true, null, List.of());
    sink.applyBlock(new LedgerPoint(100, c.announcer.headerHash()), c.announcer.block());

    LeiosCertValidationException ex =
        assertThrows(
            LeiosCertValidationException.class,
            () -> sink.applyBlock(new LedgerPoint(111, noCert.headerHash()), noCert.block()));
    assertTrue(ex.getMessage().contains("claims leios_certified"), ex.getMessage());
    assertEquals(List.of(), rec.closureSizes, "the header bit alone folds nothing");
    assertEquals(1, sink.certObservation().malformedCount());
  }

  /**
   * (+) Both switches off (the old observe-only posture) keeps the old behaviour: counted as
   * malformed and applied. A reapplication also applies it.
   */
  @Test
  void bothEscapesOffOrAReapplicationStillApplyAsBefore() {
    Chain c = chain();
    SyntheticLeiosBlocks.Built noCert =
        SyntheticLeiosBlocks.v2Block(2, 111, c.announcer.headerHash(), null, true, null, List.of());

    Recording off = new Recording();
    EbFoldingBlockSink observe = sink(off);
    observe.setCertStructuralEnforce(false);
    observe.setCertEnforce(false);
    observe.applyBlock(new LedgerPoint(100, c.announcer.headerHash()), c.announcer.block());
    observe.applyBlock(new LedgerPoint(111, noCert.headerHash()), noCert.block());
    assertEquals(1, observe.certObservation().malformedCount());
    assertEquals(111L, off.at.slot(), "observe-only applies the block");
    assertEquals(List.of(2), off.closureSizes, "and, as before F5, folds the closure on the bit");

    Recording re = new Recording();
    EbFoldingBlockSink reapply = sink(re);
    try (var scope = reapply.certEnforceGate().reapply()) {
      reapply.applyBlock(new LedgerPoint(100, c.announcer.headerHash()), c.announcer.block());
      reapply.applyBlock(new LedgerPoint(111, noCert.headerHash()), noCert.block());
    }
    assertEquals(new LedgerPoint(111, noCert.headerHash()).slot(), re.at.slot());
  }

  // ---- fixtures ---------------------------------------------------------------------------------

  /** A default-posture sink (certificate enforcement ON) whose verifier cannot verify. */
  private static EbFoldingBlockSink sink(Recording rec) {
    return new EbFoldingBlockSink(
        rec,
        (slot, ebHash) ->
            slot == 100 && Arrays.equals(ebHash, EB) ? Optional.of(CLOSURE) : Optional.empty(),
        CANNOT_VERIFY);
  }

  private record Chain(SyntheticLeiosBlocks.Built announcer, SyntheticLeiosBlocks.Built certRb) {}

  private static Chain chain() {
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(EB, 1082),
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
    return new Chain(announcer, certRb);
  }

  /** The chain store holding the adopted announcer + CertRB, and an empty overlay at the base. */
  private static final class Store implements AutoCloseable {
    final ChainDb db;
    final RawUtxoStore baseStore;
    final LsmUtxoStore overlay;
    final SnapshotUtxoLsm lsm;
    final LedgerPoint base = new LedgerPoint(50, filled(32, 0x50));

    private Store(Path dir, Chain c) throws Exception {
      db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
      baseStore = RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
      overlay = LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      db.addBlock(
          new ChainDb.Block(
              1, 100, c.announcer.headerHash(), new byte[0], new byte[] {1}, c.announcer.block()));
      db.addBlock(
          new ChainDb.Block(
              2,
              111,
              c.certRb.headerHash(),
              c.announcer.headerHash(),
              new byte[] {2},
              c.certRb.block()));
      lsm = new SnapshotUtxoLsm(null, 0, baseStore, overlay, base, 16, 8, null);
    }

    static Store open(Path dir, Chain c) throws Exception {
      return new Store(dir, c);
    }

    @Override
    public void close() throws Exception {
      overlay.close();
      baseStore.close();
      db.close();
    }
  }

  /** Records each closure apply; an applied point for the re-derive's shortfall check. */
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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
