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
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume.Validated;
import com.zw3rk.bean.ledger.conway.DRepActivity;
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
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WP-D coverage for {@link SettledLedgerCheckpointer}: an independent settled-frontier σ+gov fold
 * that writes a {@link LedgerCheckpoint} at the settled tip. Proves the <b>write ⇄ resume</b>
 * round-trip end-to-end — the bundle it writes, restored via the WP-C {@link
 * LedgerCheckpointResume}, reproduces exactly what a control fold of the same settled range
 * produces — and the fail-safe: with no aligned #78 η checkpoint it writes nothing (never a torn
 * set a resume would half-honour).
 */
final class SettledLedgerCheckpointerTest {

  private static final int NET = 0;
  private static final HexFormat HEX = HexFormat.of();

  @Test
  void writesAConsistentBundleAtTheSettledTipThatRestoresToTheFoldedState(@TempDir Path dir)
      throws Exception {
    byte[] poolId = fill(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);
    try (ChainDb db = chain(dir.resolve("chain"), poolId)) {
      long settledSlot = db.settledTip().orElseThrow().slotNo();
      byte[] settledHash = db.settledTip().orElseThrow().hash();

      // The #78 η checkpoint must already key to the settled tip (the consistency gate).
      writeEtaCheckpoint(dir, settledSlot, settledHash);

      // The settled-frontier trackers, seeded fresh at the (unstored) snapshot base.
      LedgerStateTracker settledTracker = seededTracker();
      GovernanceTracker settledGov = trackedGov();
      SettledLedgerCheckpointer ck =
          new SettledLedgerCheckpointer(
              settledTracker, settledGov, dir, new LedgerPoint(100, hashFor(0)));

      Optional<Long> wrote = ck.advance(db);
      assertTrue(wrote.isPresent(), "advance folds to the settled tip + writes the bundle");
      assertEquals(settledSlot, wrote.get(), "the bundle covers the settled tip");

      // The bundle on disk restores + validates (WP-C) — the write ⇄ resume round-trip.
      Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);
      assertTrue(loaded.isPresent(), "the bundle was written");
      Validated v =
          LedgerCheckpointResume.validate(
                  loaded,
                  db,
                  new LedgerPoint(settledSlot, settledHash),
                  PraosNonceCheckpoint.readFrom(PraosNonceCheckpoint.defaultPath(dir)))
              .orElseThrow();
      assertEquals(settledSlot, v.settledPoint().slot(), "validated at the settled tip");

      // Ground truth: a control composite folded over the SAME settled range must produce the
      // identical σ + gov the checkpointer wrote (and the restore reproduces).
      Control control = controlFold(dir.resolve("control"), db, settledSlot);
      assertArrayEquals(
          LedgerStateCheckpointCodec.encode(control.tracker.ledgerState().snapshot()),
          loaded.get().sigma(),
          "the written σ equals a control fold of the settled range");
      assertArrayEquals(
          GovStateCheckpointCodec.encode(control.gov.govState(), control.gov.delegationState()),
          loaded.get().governance(),
          "the written gov equals a control fold of the settled range");

      // And restoring reproduces the control's accounting snapshot byte-exactly (the incremental
      // UTxO stake is re-derived from the overlay at boot, not from the codec — covered by the
      // parity
      // test; here the settled snapshot itself must round-trip). The control pool is registered.
      LedgerState restored = new LedgerState();
      restored.restore(LedgerStateCheckpointCodec.decode(v.checkpoint().sigma()));
      assertArrayEquals(
          LedgerStateCheckpointCodec.encode(control.tracker.ledgerState().snapshot()),
          LedgerStateCheckpointCodec.encode(restored.snapshot()),
          "the restored σ snapshot re-encodes identical to the control fold");
      assertTrue(
          control.tracker.isPoolRegistered(poolHex), "the control fold registered the pool σ-side");
      control.close();
    }
  }

  /**
   * PARAM-RESTORE (phase 2): the parameter history is written next to the checkpoint, keyed to the
   * same settled point, and a node that sets no source writes none (so a resume that needs it is
   * refused, which {@code LedgerCheckpointResumeTest} pins).
   */
  @Test
  void writesTheParamHistorySidecarForTheSettledPointOnlyWhenASourceIsSet(@TempDir Path dir)
      throws Exception {
    byte[] poolId = fill(28, 0xAA);
    try (ChainDb db = chain(dir.resolve("chain"), poolId)) {
      long settledSlot = db.settledTip().orElseThrow().slotNo();
      byte[] settledHash = db.settledTip().orElseThrow().hash();
      writeEtaCheckpoint(dir, settledSlot, settledHash);
      com.zw3rk.bean.network.protocols.Point settled =
          com.zw3rk.bean.network.protocols.Point.at(settledSlot, settledHash);

      SettledLedgerCheckpointer without =
          new SettledLedgerCheckpointer(
              seededTracker(), trackedGov(), dir, new LedgerPoint(100, hashFor(0)));
      assertTrue(without.advance(db).isPresent());
      assertTrue(
          ParamHistorySidecarStore.probe(dir, settled).payload().isEmpty(),
          "no source set: no sidecar");

      java.util.List<com.zw3rk.bean.network.protocols.Point> asked =
          new java.util.ArrayList<>();
      SettledLedgerCheckpointer with =
          new SettledLedgerCheckpointer(
              seededTracker(), trackedGov(), dir, new LedgerPoint(100, hashFor(0)));
      with.setParamHistorySidecar(
          point -> {
            asked.add(point);
            return Optional.of(new byte[] {7, 7});
          });
      assertTrue(with.advance(db).isPresent());
      assertEquals(1, asked.size());
      assertEquals(settledSlot, asked.get(0).slotNo(), "asked for the settled point");
      assertArrayEquals(
          new byte[] {7, 7},
          ParamHistorySidecarStore.load(dir, settled).orElseThrow(),
          "the sidecar holds the source's payload for the settled point");
    }
  }

  @Test
  void withoutAnAlignedEtaCheckpointItWritesNothing(@TempDir Path dir) throws Exception {
    byte[] poolId = fill(28, 0xAA);
    try (ChainDb db = chain(dir.resolve("chain"), poolId)) {
      long settledSlot = db.settledTip().orElseThrow().slotNo();
      // No η checkpoint at all.
      SettledLedgerCheckpointer ck =
          new SettledLedgerCheckpointer(
              seededTracker(), new GovernanceTracker(), dir, new LedgerPoint(100, hashFor(0)));
      assertTrue(ck.advance(db).isEmpty(), "no η checkpoint ⇒ no LedgerCheckpoint written");
      assertTrue(LedgerCheckpointStore.load(dir).isEmpty(), "nothing on disk");

      // An η checkpoint at a DIFFERENT (stale) point must also block the write — never a torn set.
      writeEtaCheckpoint(dir, settledSlot - 1, hashFor(0xEE));
      assertTrue(ck.advance(db).isEmpty(), "η at a mismatched point ⇒ still no write");
      assertTrue(LedgerCheckpointStore.load(dir).isEmpty(), "still nothing on disk");
    }
  }

  @Test
  void boundedAdvanceFailsClosedBeforeScanningPastItsBlockCeiling(@TempDir Path dir)
      throws Exception {
    byte[] poolId = fill(28, 0xAA);
    try (ChainDb db = chain(dir.resolve("chain"), poolId)) {
      long settledSlot = db.settledTip().orElseThrow().slotNo();
      writeEtaCheckpoint(dir, settledSlot, db.settledTip().orElseThrow().hash());
      SettledLedgerCheckpointer ck =
          new SettledLedgerCheckpointer(
              seededTracker(), new GovernanceTracker(), dir, new LedgerPoint(100, hashFor(0)));

      SettledLedgerCheckpointer.AdvanceResult result = ck.advanceBounded(db, 1, Long.MAX_VALUE);
      assertTrue(
          result.writtenSlot().isEmpty(),
          "the best-effort writer must fail closed at its scan ceiling");
      assertEquals(1, result.blocksScanned());
      assertTrue(result.immutableBytesScanned() > 0);
      assertTrue(LedgerCheckpointStore.load(dir).isEmpty());
    }
  }

  // ── fixtures
  // ────────────────────────────────────────────────────────────────────────────────────

  private record Control(LedgerStateTracker tracker, GovernanceTracker gov) {
    void close() {}
  }

  /** A control composite folded over the settled range (blockNo ≤ the settled tip). */
  private static Control controlFold(Path dir, ChainDb db, long settledSlot) {
    LedgerStateTracker tracker = seededTracker();
    GovernanceTracker gov = trackedGov();
    BlockSink sink = new CompositeBlockSink(java.util.List.of(tracker, gov));
    Optional<ImmutableDb.StoredBlock> cur = db.next(null);
    while (cur.isPresent() && cur.get().slotNo() <= settledSlot) {
      ImmutableDb.StoredBlock b = cur.get();
      sink.applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
      cur = db.next(b.hash());
    }
    return new Control(tracker, gov);
  }

  /**
   * A governance tracker over an empty state that tracks the DRep expiries (none is registered):
   * the boot gate resumes only from a checkpoint of a state that tracks them.
   */
  private static GovernanceTracker trackedGov() {
    return new GovernanceTracker(
        GovState.EMPTY.withDRepActivity(DRepActivity.EMPTY), VoteDelegationState.EMPTY);
  }

  private static void writeEtaCheckpoint(Path dir, long slot, byte[] hash) {
    Nonce n = Nonce.NEUTRAL;
    new PraosNonceCheckpoint(slot, hash, 0L, new PraosNonces(n, n, n, n, n), Map.of())
        .writeTo(PraosNonceCheckpoint.defaultPath(dir));
  }

  /**
   * A 4-block k=1 chain: block 0 registers + funds + delegates to a pool; blocks 1..3 are plain.
   * Blocks 0..2 settle (settled tip = block 2), block 3 is the volatile tip.
   */
  private static ChainDb chain(Path dir, byte[] poolId) {
    byte[] cred = fill(28, 0x55);
    byte[] reg =
        conwayBlockWithTxs(
            poolRegBody(poolId, fill(32, 0x01)),
            bodyWithOutput(baseAddress(0x55), 100L),
            delegationBody(cred, poolId));
    byte[] plain = conwayBlockWithTxs();
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    db.addBlock(new ChainDb.Block(0, 101, hashFor(1), hashFor(0), bareHeader(), reg));
    db.addBlock(new ChainDb.Block(1, 102, hashFor(2), hashFor(1), bareHeader(), plain));
    db.addBlock(new ChainDb.Block(2, 103, hashFor(3), hashFor(2), bareHeader(), plain));
    db.addBlock(new ChainDb.Block(3, 104, hashFor(4), hashFor(3), bareHeader(), plain));
    db.awaitSettled();
    return db;
  }

  private static LedgerStateTracker seededTracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  // ── block/tx fixtures (copied from ParallelSettledReplayTest) ──────────────────────────────────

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

  private static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }
}
