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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The #157 <b>WP-E merge gate</b>: byte-exact parity between a <em>fresh-fold-from-snapshot</em>
 * and a <em>write-checkpoint-then-restore-from-it</em> run of the <b>production</b> fold. It is the
 * offline synthetic-soak the plan ({@code lode/plan/157-ledger-checkpoint-resume.md} §Rollout)
 * requires before the owner-gated live flip: drive settled history through the real {@link
 * LedgerStateTracker} + {@link GovernanceTracker} + {@link SnapshotUtxoLsm} both ways and assert
 * the σ ({@link LedgerState#snapshot()}) and governance ({@link GovStateCheckpointCodec}) states
 * are byte-identical — <b>including across an epoch boundary</b> (the mark/set/go rotation, where a
 * wrong incremental-stake re-derivation would drift σ — the #149 wedge) and <b>after a
 * rollback</b>.
 *
 * <p>This is the deterministic, CI-able counterpart of the runtime verify-and-flag mode: it proves
 * that restoring σ+gov at a settled checkpoint and folding only {@code (checkpoint, tip]} lands the
 * <b>identical</b> state a full fresh fold produces — the whole safety premise of the fast restart.
 * The oracle is the proven serial {@link SettledSinkReplay}; parity holds under both the serial and
 * the CPU-bound {@link ParallelSettledReplay} drivers. Modelled on {@code
 * ParallelSettledReplayTest} / {@code SyntheticSigmaExactnessTest}.
 */
final class LedgerCheckpointParityTest {

  private static final int NET = 0;
  private static final HexFormat HEX = HexFormat.of();

  // Preview: 86_400-slot epochs from genesis; slot 86_500 is epoch 1 — the boundary the restore
  // must cross correctly (mark/set/go rotation of the restored, re-derived σ).
  private static final long BOUNDARY_SLOT = 86_500L;

  // ── the driver: fresh-fold ≡ restore-from-checkpoint, byte-exact, across an epoch boundary
  // ──────

  @Test
  void restoreThenFoldMatchesFreshFoldByteExactAcrossEpochBoundary(@TempDir Path dir)
      throws Exception {
    ByteExactParity p = runParity(dir, /* parallel= */ false);
    assertArrayEquals(
        p.freshSigma,
        p.restoredSigma,
        "σ (LedgerState.snapshot) must be byte-identical: restore-from-checkpoint + fold"
            + " (checkpoint, tip] ≡ fresh-fold (snapshot, tip], across the epoch boundary");
    assertArrayEquals(
        p.freshGov, p.restoredGov, "governance state must be byte-identical restore-vs-fresh-fold");
    // Sanity: the σ blob is non-trivial (a real rotated mark/set/go), not two empty snapshots.
    assertTrue(p.freshSigma.length > 64, "the σ checkpoint carries real rotated state");
    // The pool's delegated σ survived the restore + boundary identically on both paths.
    assertEquals(
        p.freshDelegatedStake,
        p.restoredDelegatedStake,
        "delegated σ across the restore + epoch boundary matches the fresh fold");
    assertEquals(100L, p.restoredDelegatedStake, "the funded+delegated 100 is carried through");
    assertEquals(p.freshEpoch, p.restoredEpoch, "both paths land in the same epoch");
    assertEquals(1L, p.restoredEpoch, "the restore crossed the boundary into epoch 1");
  }

  @Test
  void restoreThenFoldMatchesFreshFoldUnderParallelReplayDriver(@TempDir Path dir)
      throws Exception {
    // The live producer uses the CPU-bound ParallelSettledReplay; parity must hold there too.
    ByteExactParity p = runParity(dir, /* parallel= */ true);
    assertArrayEquals(p.freshSigma, p.restoredSigma, "σ parity under the parallel replay driver");
    assertArrayEquals(p.freshGov, p.restoredGov, "gov parity under the parallel replay driver");
  }

  @Test
  void restoreThenFoldSurvivesARollbackByteExact(@TempDir Path dir) throws Exception {
    // A reorg past the boundary must roll the restored σ back and re-apply forward to the identical
    // state — the leadership path must survive a rollback after a checkpoint resume. Fold the
    // restored tracker to the tip, roll back to before the boundary, then re-apply the tail; the
    // result must equal a control tracker that folded straight to the tip with no rollback.
    Chain chain = buildChain(dir.resolve("chain"));

    // Restore at the mid (settled) point, then fold the tail with a rollback in the middle.
    Restored restored = restoreAtMid(dir.resolve("rb-restored"), chain);
    LedgerStateTracker t = restored.tracker;
    // Apply the whole tail [mid+1 .. tip] once.
    for (Chain.Blk b : chain.tail) {
      t.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
    }
    byte[] afterFull = LedgerStateCheckpointCodec.encode(t.ledgerState().snapshot());
    // Roll back to just before the boundary block and re-apply the tail from there.
    t.rollbackTo(new LedgerPoint(chain.midSlot, chain.midHash));
    for (Chain.Blk b : chain.tail) {
      t.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
    }
    byte[] afterRollbackReapply = LedgerStateCheckpointCodec.encode(t.ledgerState().snapshot());
    restored.close();
    chain.close();

    assertArrayEquals(
        afterFull,
        afterRollbackReapply,
        "a rollback-past-the-boundary + re-apply on a checkpoint-restored tracker lands"
            + " byte-exact");
  }

  // ── the shared parity run
  // ───────────────────────────────────────────────────────────────────────

  private record ByteExactParity(
      byte[] freshSigma,
      byte[] restoredSigma,
      byte[] freshGov,
      byte[] restoredGov,
      long freshDelegatedStake,
      long restoredDelegatedStake,
      long freshEpoch,
      long restoredEpoch) {}

  private ByteExactParity runParity(Path dir, boolean parallel) throws Exception {
    Chain chain = buildChain(dir.resolve("chain"));
    String poolHex = HEX.formatHex(chain.poolId);

    // (A) FRESH-FOLD control: a fresh σ + gov + overlay, fold the WHOLE settled residue
    // (snapshot, tip] exactly as today's boot does.
    Composite fresh = newComposite(dir.resolve("fresh"), chain);
    replay(chain.db, fresh.sink, chain.snapshot, parallel);
    byte[] freshSigma = LedgerStateCheckpointCodec.encode(fresh.tracker.ledgerState().snapshot());
    byte[] freshGov =
        GovStateCheckpointCodec.encode(fresh.gov.govState(), fresh.gov.delegationState());
    long freshDelegated = fresh.tracker.liveDelegatedStake(poolHex);
    long freshEpoch = fresh.tracker.currentEpoch();

    // (B) RESTORE path: fold only up to the mid (settled) point, WRITE a checkpoint there, then
    // RESTORE into a fresh tracker (+ re-derive the incremental stake from the overlay-at-mid, the
    // production restore step) and fold only the residual (mid, tip] — the fast-restart resume.
    Restored restored = restoreAtMid(dir.resolve("restored"), chain);
    for (Chain.Blk b : chain.tail) {
      restored.tracker.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
      restored.gov.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
    }
    byte[] restoredSigma =
        LedgerStateCheckpointCodec.encode(restored.tracker.ledgerState().snapshot());
    byte[] restoredGov =
        GovStateCheckpointCodec.encode(restored.gov.govState(), restored.gov.delegationState());
    long restoredDelegated = restored.tracker.liveDelegatedStake(poolHex);
    long restoredEpoch = restored.tracker.currentEpoch();

    fresh.close();
    restored.close();
    chain.close();
    return new ByteExactParity(
        freshSigma,
        restoredSigma,
        freshGov,
        restoredGov,
        freshDelegated,
        restoredDelegated,
        freshEpoch,
        restoredEpoch);
  }

  /**
   * The restore half of the fast restart: fold the settled chain up to the mid point into a fresh
   * composite, encode a {@link LedgerCheckpoint} there, then restore σ+gov into a fresh tracker
   * pair — re-deriving the incremental UTxO stake from the overlay-at-mid (the production {@code
   * forEachLiveOutput} step), since the codec deliberately omits it. Returns the restored trackers
   * positioned at the mid point, ready to fold the tail.
   */
  private Restored restoreAtMid(Path dir, Chain chain) throws Exception {
    // Fold [snapshot, mid] into a source composite to produce the checkpoint bytes at the mid
    // point.
    Composite src = newComposite(dir.resolve("src"), chain);
    for (Chain.Blk b : chain.head) {
      src.sink.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
    }
    byte[] sigma = LedgerStateCheckpointCodec.encode(src.tracker.ledgerState().snapshot());
    byte[] gov = GovStateCheckpointCodec.encode(src.gov.govState(), src.gov.delegationState());
    LedgerCheckpoint cp = new LedgerCheckpoint(chain.midPoint(), sigma, gov);
    src.close();

    // The restored overlay: rebuild it to the mid point (the durable UTxO the resume keeps) so the
    // incremental-stake re-derivation sees exactly the live UTxO the fresh fold had at mid.
    RestoredStores stores = newStores(dir.resolve("dst"), chain);
    for (Chain.Blk b : chain.head) {
      stores.utxo.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
    }

    // RESTORE σ: LedgerState.restore(decode) + re-derive incremental stake from the overlay-at-mid.
    LedgerState ls = new LedgerState();
    ls.restore(LedgerStateCheckpointCodec.decode(cp.sigma()));
    stores.utxo.forEachLiveOutput(ls::seedUtxo);
    LedgerStateTracker tracker = new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));

    // RESTORE gov: decode the bundle into a fresh GovernanceTracker.
    GovStateCheckpointCodec.GovStateCheckpoint gc = GovStateCheckpointCodec.decode(cp.governance());
    GovernanceTracker govTracker = new GovernanceTracker(gc.gov(), gc.voteDelegation());
    return new Restored(tracker, govTracker, stores);
  }

  private static void replay(ChainDb db, BlockSink sink, LedgerPoint from, boolean parallel) {
    if (parallel) {
      ParallelSettledReplay.rebuild(db, sink, from);
    } else {
      SettledSinkReplay.rebuild(db, sink, from);
    }
  }

  // ── the synthetic settled chain (snapshot → head(mid) → tail(tip), crossing a boundary)
  // ─────────

  private static final class Chain implements AutoCloseable {
    final ChainDb db;
    final LedgerPoint snapshot;
    final byte[] poolId;
    final long midSlot;
    final byte[] midHash;
    final List<Blk> head; // (snapshot, mid] — folded before the checkpoint
    final List<Blk> tail; // (mid, tip] — folded after the restore, crosses the epoch boundary

    record Blk(long blockNo, long slot, byte[] hash, byte[] prev, byte[] raw) {}

    Chain(
        ChainDb db,
        LedgerPoint snapshot,
        byte[] poolId,
        long midSlot,
        byte[] midHash,
        List<Blk> head,
        List<Blk> tail) {
      this.db = db;
      this.snapshot = snapshot;
      this.poolId = poolId;
      this.midSlot = midSlot;
      this.midHash = midHash;
      this.head = head;
      this.tail = tail;
    }

    com.zw3rk.bean.network.protocols.Point midPoint() {
      return com.zw3rk.bean.network.protocols.Point.at(midSlot, midHash);
    }

    @Override
    public void close() throws Exception {
      db.close();
    }
  }

  private Chain buildChain(Path dir) throws Exception {
    byte[] poolId = fill(28, 0xAA);
    byte[] cred = fill(28, 0x55);
    // block 101 (head): register a pool, fund a base-address credential (100), delegate it.
    byte[] regBlock =
        conwayBlockWithTxs(
            poolRegBody(poolId, fill(32, 0x01)),
            bodyWithOutput(baseAddress(0x55), 100L),
            delegationBody(cred, poolId));
    // block 102 (head, = mid): a plain block so the mid point sits mid-epoch, pre-boundary.
    byte[] midBlock = conwayBlockWithTxs();
    // block at BOUNDARY_SLOT (tail): crosses into epoch 1 — the mark/set/go rotation.
    byte[] boundaryBlock = conwayBlockWithTxs();
    // one more tail block, in epoch 1, so the tail is non-trivial after the boundary.
    byte[] postBlock = conwayBlockWithTxs();

    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    db.addBlock(new ChainDb.Block(0, 101, hashFor(1), hashFor(0), bareHeader(), regBlock));
    db.addBlock(new ChainDb.Block(1, 102, hashFor(2), hashFor(1), bareHeader(), midBlock));
    db.addBlock(
        new ChainDb.Block(2, BOUNDARY_SLOT, hashFor(3), hashFor(2), bareHeader(), boundaryBlock));
    db.addBlock(
        new ChainDb.Block(3, BOUNDARY_SLOT + 100, hashFor(4), hashFor(3), bareHeader(), postBlock));

    List<Chain.Blk> head =
        List.of(
            new Chain.Blk(0, 101, hashFor(1), hashFor(0), regBlock),
            new Chain.Blk(1, 102, hashFor(2), hashFor(1), midBlock));
    List<Chain.Blk> tail =
        List.of(
            new Chain.Blk(2, BOUNDARY_SLOT, hashFor(3), hashFor(2), boundaryBlock),
            new Chain.Blk(3, BOUNDARY_SLOT + 100, hashFor(4), hashFor(3), postBlock));
    return new Chain(db, new LedgerPoint(100, hashFor(0)), poolId, 102, hashFor(2), head, tail);
  }

  // ── composite fixtures (UTxO + σ tracker + gov tracker), modelled on ParallelSettledReplayTest
  // ──

  private record Composite(
      SnapshotUtxoLsm utxo,
      LedgerStateTracker tracker,
      GovernanceTracker gov,
      BlockSink sink,
      AutoCloseable[] toClose) {
    void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }
  }

  private record RestoredStores(SnapshotUtxoLsm utxo, AutoCloseable[] toClose) {
    void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }
  }

  private record Restored(
      LedgerStateTracker tracker, GovernanceTracker gov, RestoredStores stores) {
    void close() throws Exception {
      stores.close();
    }
  }

  private static Composite newComposite(Path dir, Chain chain) throws Exception {
    RestoredStores stores = newStores(dir, chain);
    LedgerStateTracker tracker = seededTracker();
    GovernanceTracker gov = new GovernanceTracker();
    BlockSink sink = new CompositeBlockSink(List.of(stores.utxo, tracker, gov));
    AutoCloseable[] both = new AutoCloseable[stores.toClose.length];
    System.arraycopy(stores.toClose, 0, both, 0, stores.toClose.length);
    return new Composite(stores.utxo, tracker, gov, sink, both);
  }

  private static RestoredStores newStores(Path dir, Chain chain) throws Exception {
    // Fund the delegated credential's base address via a pre-existing UTxO the block spends? No —
    // the
    // 100 output is CREATED by the reg block, so the base store only needs the genesis funding
    // input.
    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txid(0xAA), 0, conwayTxOut(enterpriseAddr(1), 9_000L)))
                .iterator());
    LsmUtxoStore overlay =
        LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
    SnapshotUtxoLsm utxo =
        new SnapshotUtxoLsm(null, NET, base, overlay, chain.snapshot, 16, 8, null);
    return new RestoredStores(utxo, new AutoCloseable[] {overlay, base});
  }

  /** A LedgerStateTracker seeded at epoch 0 with the preview schedule (86_400-slot epochs). */
  private static LedgerStateTracker seededTracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(java.util.Map.of(), java.util.Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L); // currentEpoch 0
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  // ── block/tx fixtures (copied from ParallelSettledReplayTest / SettledSinkReplayTest)
  // ───────────

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(0)
        .writeUInt(170_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(fill(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L)
        .toByteArray();
  }

  private static byte[] conwayBlockWithTxs(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bareHeader())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] bareHeader() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] txid(int fill) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) fill);
    return id;
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
