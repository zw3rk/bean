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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.diagnostics.checkpoint.CheckpointVerifyingBlockSink.Verdict;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Validated;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The #157 hardened <b>synthetic VERIFY soak</b> — the offline stand-in for the live
 * verify-and-flag soak the plan requires before the owner flips TRUST on the mainnet producer
 * ({@code lode/plan/157-ledger-checkpoint-resume.md} §Rollout). The shipped {@link
 * LedgerCheckpointParityTest} crosses only ONE epoch boundary with a trivial tail; this soak drives
 * the <b>production</b> write + resume + verify paths over a chain crossing <b>three consecutive
 * epoch boundaries</b> (so the mark→set→go rotation fully cycles), with every stake-cert and
 * pool-retirement class exercised on both sides of the settled frontier, plus a rollback that
 * crosses a boundary. It asserts, byte-for-byte:
 *
 * <ul>
 *   <li><b>Attack 1</b> — the real {@link SettledLedgerCheckpointer}'s <em>independent</em>
 *       settled-frontier σ+gov fold (across all three boundaries) is byte-identical to a control
 *       fold of the same range (what the live tracker held at that settled point);
 *   <li><b>Attack 5</b> — restore-from-checkpoint + fold {@code (checkpoint, tip]} (the tail
 *       crossing all three boundaries + a pool reap + a de-registration) ≡ a full fresh fold, so
 *       the incremental-stake re-derivation and every rotation land identically;
 *   <li><b>rollback across a boundary</b> on a checkpoint-restored tracker is byte-exact;
 *   <li><b>0 false verdicts</b> — the {@link CheckpointVerifyingBlockSink} MATCHes at every settled
 *       point of a genuine checkpoint (never a spurious DIVERGENCE, never a false MATCH — the
 *       divergence direction is pinned by {@link
 *       Regression_157_verify_flags_sigma_and_gov_divergence}).
 * </ul>
 *
 * <p>The only non-synthesizable residue left for a live run is real-time network plumbing — the σ /
 * gov / rotation correctness this soak asserts is byte-exact and CI-able at disk speed.
 */
final class Synthetic157VerifySoakTest {

  private static final int NET = 0;

  // Preview 86_400-slot epochs. The chain crosses boundaries at 86_400 (0→1), 172_800 (1→2),
  // 259_200 (2→3) — three consecutive rotations so a delegation frozen in epoch 0 flows
  // mark→set→go.
  private static final long B1 = 86_500L; // epoch 1
  private static final long B2 = 173_000L; // epoch 2
  private static final long B3 = 259_300L; // epoch 3

  // ── Attack 5 (core gate): restore + fold (S, tip] crossing 3 boundaries ≡ fresh fold ───────────

  @Test
  void restoreThenFoldTailAcrossThreeBoundariesMatchesFreshFoldByteExact(@TempDir Path dir)
      throws Exception {
    try (Chain chain = buildChain(dir.resolve("chain"))) {
      // (A) FRESH fold [snapshot, tip] — today's boot.
      byte[][] fresh = freshFoldToTip(dir.resolve("fresh"), chain);

      // (B) RESUME: checkpoint at S (block 1, epoch 0, BEFORE any boundary), restore σ+gov,
      // re-derive
      // incremental stake from the overlay-at-S, then fold the tail [b2..tip] — which crosses ALL
      // THREE boundaries, reaps P2, and de-registers C1. Must land byte-identical to the fresh
      // fold.
      Resumed r = resumeAt(dir.resolve("resume"), chain, /* headCount= */ 2);
      for (Blk b : chain.blocks.subList(2, chain.blocks.size())) {
        r.sigma.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
        r.gov.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
      }
      byte[] resumedSigma = LedgerStateCheckpointCodec.encode(r.sigma.ledgerState().snapshot());
      byte[] resumedGov = GovStateCheckpointCodec.encode(r.gov.govState(), r.gov.delegationState());
      r.close();

      assertArrayEquals(
          fresh[0],
          resumedSigma,
          "σ: restore-at-S + fold the tail across 3 boundaries (+ reap + dereg) ≡ fresh fold");
      assertArrayEquals(fresh[1], resumedGov, "gov: restore-at-S + fold the tail ≡ fresh fold");
      // The fold really rotated (epoch 3 reached) and carries real state, not two empty snapshots.
      assertTrue(fresh[0].length > 64, "σ carries real rotated mark/set/go state");
    }
  }

  // ── Attack 1: the REAL SettledLedgerCheckpointer's second fold ≡ the main fold, across
  // boundaries ─

  @Test
  void settledCheckpointerFoldAcrossBoundariesEqualsMainFoldAtSettledPoint(@TempDir Path dir)
      throws Exception {
    try (Chain chain = buildChain(dir.resolve("chain"))) {
      long settledSlot = chain.db.settledTip().orElseThrow().slotNo();
      byte[] settledHash = chain.db.settledTip().orElseThrow().hash();
      // The settled tip must be deep enough to have crossed the boundaries in the SETTLED fold.
      assertTrue(settledSlot >= B3, "the settled fold itself crosses all three boundaries");

      // The #78 η checkpoint keys to the settled tip (the write's consistency gate).
      writeEtaCheckpoint(dir.resolve("resume"), settledSlot, settledHash);

      // Drive the PRODUCTION settled-frontier writer, seeded at the snapshot base like the live
      // path.
      LedgerStateTracker settledSigma = seededTracker();
      GovernanceTracker settledGov = seededGov();
      SettledLedgerCheckpointer ck =
          new SettledLedgerCheckpointer(
              settledSigma, settledGov, dir.resolve("resume"), chain.snapshot);
      Optional<Long> wrote = ck.advance(chain.db);
      assertTrue(wrote.isPresent(), "the settled checkpointer folded to the tip and wrote");
      assertEquals(settledSlot, wrote.get(), "the bundle covers the settled tip");

      // Ground truth: a control fold of the SAME settled range (what the live tracker held there).
      Control control = controlFoldTo(chain.db, settledSlot);
      LedgerCheckpoint loaded = LedgerCheckpointStore.load(dir.resolve("resume")).orElseThrow();
      assertArrayEquals(
          LedgerStateCheckpointCodec.encode(control.sigma.ledgerState().snapshot()),
          loaded.sigma(),
          "the SettledLedgerCheckpointer's σ (3 boundaries in the settled fold) ≡ the main fold");
      assertArrayEquals(
          GovStateCheckpointCodec.encode(control.gov.govState(), control.gov.delegationState()),
          loaded.governance(),
          "the SettledLedgerCheckpointer's gov ≡ the main fold at the settled point");

      // And it validates (WP-C) at the settled tip — the full write⇄resume round-trip.
      Validated v =
          LedgerCheckpointResume.validate(
                  Optional.of(loaded),
                  chain.db,
                  new LedgerPoint(settledSlot, settledHash),
                  PraosNonceCheckpoint.readFrom(
                      PraosNonceCheckpoint.defaultPath(dir.resolve("resume"))))
              .orElseThrow();
      assertEquals(settledSlot, v.settledPoint().slot(), "validated at the settled tip");
    }
  }

  // ── rollback across a boundary on a restored tracker ───────────────────────────────────────────

  @Test
  void rollbackAcrossABoundaryOnARestoredTrackerIsByteExact(@TempDir Path dir) throws Exception {
    try (Chain chain = buildChain(dir.resolve("chain"))) {
      Resumed r = resumeAt(dir.resolve("resume"), chain, /* headCount= */ 2);
      List<Blk> tail = chain.blocks.subList(2, chain.blocks.size());

      // Fold the whole tail once (crosses all 3 boundaries).
      for (Blk b : tail) {
        r.sigma.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
      }
      byte[] afterFull = LedgerStateCheckpointCodec.encode(r.sigma.ledgerState().snapshot());

      // Roll back to BEFORE the second boundary (to the block b2 at slot B1, epoch 1) and re-apply
      // the tail from there — a reorg that reverses two boundary rotations + the reap + the dereg,
      // then replays them. The restored tracker must land byte-exact.
      r.sigma.rollbackTo(new LedgerPoint(B1, hashFor(3)));
      for (Blk b : tail) {
        r.sigma.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
      }
      byte[] afterRollback = LedgerStateCheckpointCodec.encode(r.sigma.ledgerState().snapshot());
      r.close();

      assertArrayEquals(
          afterFull,
          afterRollback,
          "a rollback across two boundaries + re-apply on a checkpoint-restored tracker is"
              + " byte-exact");
    }
  }

  // ── 0 false verdicts: verify MATCHes at the settled point of a genuine checkpoint ─────────────

  @Test
  void verifyMatchesAtGenuineCheckpointNeverFalselyDiverges(@TempDir Path dir) throws Exception {
    try (Chain chain = buildChain(dir.resolve("chain"))) {
      // A genuine checkpoint captured at S (block 1) by a control fold.
      long sSlot = chain.blocks.get(1).slot;
      byte[] sHash = chain.blocks.get(1).hash;
      Control at = controlFoldTo(chain.db, sSlot);
      LedgerCheckpoint cp =
          new LedgerCheckpoint(
              com.zw3rk.bean.network.protocols.Point.at(sSlot, sHash),
              LedgerStateCheckpointCodec.encode(at.sigma.ledgerState().snapshot()),
              GovStateCheckpointCodec.encode(at.gov.govState(), at.gov.delegationState()));
      Validated validated = new Validated(cp, new LedgerPoint(sSlot, sHash));

      // Fold a FRESH σ+gov through the verify decorator over the whole chain; it must MATCH at S.
      LedgerStateTracker sigma = seededTracker();
      GovernanceTracker gov = seededGov();
      BlockSink core = new CompositeBlockSink(List.of(sigma, gov));
      CheckpointVerifyingBlockSink verify =
          new CheckpointVerifyingBlockSink(core, validated, sigma, gov);
      for (Blk b : chain.blocks) {
        verify.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
      }
      assertEquals(
          Verdict.MATCH,
          verify.verdict(),
          "a genuine checkpoint MATCHes at its settled point — no false DIVERGENCE across the"
              + " soak");
    }
  }

  // ── the resume half of the fast restart (WP-C production step) ─────────────────────────────────

  private record Resumed(LedgerStateTracker sigma, GovernanceTracker gov, AutoCloseable[] toClose) {
    void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }
  }

  /**
   * Fold [snapshot, S=blocks[headCount-1]] into a source composite to produce the checkpoint bytes,
   * then restore σ+gov into a fresh tracker pair — re-deriving the incremental UTxO stake from the
   * overlay-rebuilt-to-S (the production {@code forEachLiveOutput} step), exactly as {@code
   * FullNodeMain.buildLedgerStateTracker} does on a TRUST resume.
   */
  private Resumed resumeAt(Path dir, Chain chain, int headCount) throws Exception {
    List<Blk> head = chain.blocks.subList(0, headCount);
    // Source composite → checkpoint bytes at S.
    Stores srcStores = newStores(dir.resolve("src"), chain);
    LedgerStateTracker srcSigma = seededTracker();
    GovernanceTracker srcGov = seededGov();
    BlockSink src = new CompositeBlockSink(List.of(srcStores.utxo, srcSigma, srcGov));
    for (Blk b : head) {
      src.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
    }
    byte[] sigma = LedgerStateCheckpointCodec.encode(srcSigma.ledgerState().snapshot());
    byte[] gov = GovStateCheckpointCodec.encode(srcGov.govState(), srcGov.delegationState());
    srcStores.close();

    // Restore overlay to S (the durable UTxO the resume keeps).
    Stores dst = newStores(dir.resolve("dst"), chain);
    for (Blk b : head) {
      dst.utxo.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
    }
    // RESTORE σ: LedgerState.restore(decode) + re-derive incremental stake from the overlay-at-S.
    LedgerState ls = new LedgerState();
    ls.restore(LedgerStateCheckpointCodec.decode(sigma));
    dst.utxo.forEachLiveOutput(ls::seedUtxo);
    LedgerStateTracker tracker = new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
    // RESTORE gov.
    GovStateCheckpointCodec.GovStateCheckpoint gc = GovStateCheckpointCodec.decode(gov);
    GovernanceTracker govTracker = new GovernanceTracker(gc.gov(), gc.voteDelegation());
    return new Resumed(tracker, govTracker, dst.toClose);
  }

  private byte[][] freshFoldToTip(Path dir, Chain chain) throws Exception {
    Stores stores = newStores(dir, chain);
    LedgerStateTracker sigma = seededTracker();
    GovernanceTracker gov = seededGov();
    BlockSink sink = new CompositeBlockSink(List.of(stores.utxo, sigma, gov));
    for (Blk b : chain.blocks) {
      sink.applyBlock(new LedgerPoint(b.slot, b.hash), b.raw);
    }
    byte[] s = LedgerStateCheckpointCodec.encode(sigma.ledgerState().snapshot());
    byte[] g = GovStateCheckpointCodec.encode(gov.govState(), gov.delegationState());
    stores.close();
    return new byte[][] {s, g};
  }

  private record Control(LedgerStateTracker sigma, GovernanceTracker gov) {}

  /** A control fold over the settled range (blockNo whose slot ≤ {@code settledSlot}). */
  private static Control controlFoldTo(ChainDb db, long settledSlot) {
    LedgerStateTracker sigma = seededTracker();
    GovernanceTracker gov = seededGov();
    BlockSink sink = new CompositeBlockSink(List.of(sigma, gov));
    Optional<ImmutableDb.StoredBlock> cur = db.next(null);
    while (cur.isPresent() && cur.get().slotNo() <= settledSlot) {
      ImmutableDb.StoredBlock b = cur.get();
      sink.applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
      cur = db.next(b.hash());
    }
    return new Control(sigma, gov);
  }

  private static void writeEtaCheckpoint(Path dir, long slot, byte[] hash) {
    Nonce n = Nonce.NEUTRAL;
    new PraosNonceCheckpoint(slot, hash, 0L, new PraosNonces(n, n, n, n, n), Map.of())
        .writeTo(PraosNonceCheckpoint.defaultPath(dir));
  }

  // ── the synthetic chain: reg/delegate + a scheduled retirement + a dereg, crossing 3 boundaries
  // ─

  private record Blk(long blockNo, long slot, byte[] hash, byte[] raw) {}

  private static final class Chain implements AutoCloseable {
    final ChainDb db;
    final LedgerPoint snapshot;
    final List<Blk> blocks;

    Chain(ChainDb db, LedgerPoint snapshot, List<Blk> blocks) {
      this.db = db;
      this.snapshot = snapshot;
      this.blocks = blocks;
    }

    @Override
    public void close() throws Exception {
      db.close();
    }
  }

  private Chain buildChain(Path dir) throws Exception {
    byte[] pool1 = fill(28, 0xAA);
    byte[] pool2 = fill(28, 0xBB);
    byte[] c1 = fill(28, 0x55);
    byte[] c2 = fill(28, 0x66);

    // b0 (epoch 0): register two pools, fund + delegate C1(100)→P1 and C2(50)→P2.
    byte[] b0 =
        conwayBlockWithTxs(
            poolRegBody(pool1, fill(32, 0x01)),
            bodyWithOutput(baseAddress(0x55), 100L),
            delegationBody(c1, pool1),
            poolRegBody(pool2, fill(32, 0x02)),
            bodyWithOutput(baseAddress(0x66), 50L),
            delegationBody(c2, pool2));
    // b1 (epoch 0, = S): schedule P2 retirement at epoch 2 (reaped at boundary B2).
    byte[] b1 = conwayBlockWithTxs(poolRetireBody(pool2, 2L));
    // b2 (epoch 1): boundary B1 — freezes the epoch-0 mark (C1→P1, C2→P2).
    byte[] b2 = conwayBlockWithTxs();
    // b3 (epoch 2): boundary B2 — P2 reaped; also de-register C1 (drops C1's 100 from P1).
    byte[] b3 = conwayBlockWithTxs(deregBody(c1));
    // b4 (epoch 3): boundary B3.
    byte[] b4 = conwayBlockWithTxs();
    // b5 (epoch 3): tail tip.
    byte[] b5 = conwayBlockWithTxs();

    // The snapshot base sits at slot 50 — STRICTLY below the first stored block (b0 @ slot 100), as
    // a real Mithril snapshot point does. (If b0 shared the base's slot, the off-heap overlay's
    // resume-slot guard would skip it and the incremental-stake re-derivation would see no
    // outputs.)
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    db.addBlock(new ChainDb.Block(0, 100, hashFor(1), hashFor(0), bareHeader(), b0));
    db.addBlock(new ChainDb.Block(1, 200, hashFor(2), hashFor(1), bareHeader(), b1));
    db.addBlock(new ChainDb.Block(2, B1, hashFor(3), hashFor(2), bareHeader(), b2));
    db.addBlock(new ChainDb.Block(3, B2, hashFor(4), hashFor(3), bareHeader(), b3));
    db.addBlock(new ChainDb.Block(4, B3, hashFor(5), hashFor(4), bareHeader(), b4));
    db.addBlock(new ChainDb.Block(5, B3 + 10, hashFor(6), hashFor(5), bareHeader(), b5));
    db.awaitSettled();

    List<Blk> blocks =
        List.of(
            new Blk(0, 100, hashFor(1), b0),
            new Blk(1, 200, hashFor(2), b1),
            new Blk(2, B1, hashFor(3), b2),
            new Blk(3, B2, hashFor(4), b3),
            new Blk(4, B3, hashFor(5), b4),
            new Blk(5, B3 + 10, hashFor(6), b5));
    return new Chain(db, new LedgerPoint(50, hashFor(0)), blocks);
  }

  // ── trackers seeded with a rich, non-trivial gov (unchanged by the folded blocks) ──────────────

  private static LedgerStateTracker seededTracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /** A rich gov seed: a tabled InfoAction + a staker→DRep delegation + a registered DRep set. */
  private static GovernanceTracker seededGov() {
    var id = new com.zw3rk.bean.ledger.conway.Governance.GovActionId(fill(32, 0x09), 0);
    var proc =
        new com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure(
            5_000L,
            rewardAcct(fill(28, 0x10)),
            new com.zw3rk.bean.ledger.conway.Governance.GovAction.InfoAction());
    Credential drep = Credential.keyHash(fill(28, 0x50));
    Credential scriptDRep = Credential.scriptHash(fill(28, 0x51));
    // With the expiries of its two DReps: the checkpoint gate resumes only from a state that
    // tracks them. No folded block moves one.
    GovState gov =
        GovState.restore(Map.of(id, proc), Map.of(), Map.of())
            .withDRepActivity(DRepActivity.of(Map.of(drep, 20L, scriptDRep, 20L), 0L));
    VoteDelegationState deleg =
        VoteDelegationState.restore(
            Map.of(Credential.keyHash(fill(28, 0x60)), new DRep.Credentialed(drep)),
            Set.of(drep, scriptDRep));
    return new GovernanceTracker(gov, deleg);
  }

  private static byte[] rewardAcct(byte[] keyHash28) {
    byte[] acct = new byte[29];
    acct[0] = (byte) 0xE0;
    System.arraycopy(keyHash28, 0, acct, 1, 28);
    return acct;
  }

  // ── UTxO stores (overlay for incremental-stake re-derivation) ──────────────────────────────────

  private record Stores(SnapshotUtxoLsm utxo, AutoCloseable[] toClose) {
    void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }
  }

  private static Stores newStores(Path dir, Chain chain) throws Exception {
    RawUtxoStore base =
        RawUtxoStore.build(
            dir.resolve("base"),
            List.of(new RawUtxoStore.Entry(txid(0xAA), 0, conwayTxOut(enterpriseAddr(1), 9_000L)))
                .iterator());
    LsmUtxoStore overlay =
        LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
    SnapshotUtxoLsm utxo =
        new SnapshotUtxoLsm(null, NET, base, overlay, chain.snapshot, 16, 8, null);
    return new Stores(utxo, new AutoCloseable[] {overlay, base});
  }

  // ── block / tx / cert fixtures ─────────────────────────────────────────────────────────────────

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

  /** A deregistration cert body: certs = [ [1, [0, staker]] ]. */
  private static byte[] deregBody(byte[] staker) {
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
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .toByteArray();
  }

  /** A pool-retirement cert body: certs = [ [4, poolId, epoch] ]. */
  private static byte[] poolRetireBody(byte[] poolId, long epoch) {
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
        .writeUInt(4)
        .writeBytes(poolId)
        .writeUInt(epoch)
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

  private static byte[] enterpriseAddr(int fillByte) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fillByte);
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

  private static byte[] txid(int fillByte) {
    return fill(32, fillByte);
  }

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
