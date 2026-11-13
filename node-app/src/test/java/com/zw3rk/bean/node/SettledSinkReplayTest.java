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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Fast-restart RCA (lode/research/consensus/fast-restart-rca.md) — a snapshot-bootstrapped node must
 * advance its live UTxO + σ sink from the LOCAL settled chain on restart, at disk speed, rather than
 * network-re-following the whole post-snapshot residue (~28 min, ~23 slots/s live on the mainnet
 * producer, 2026-07-20).
 *
 * <p>The settled chain IS persisted (the {@link ChainDb} settler drains the beyond-k backlog to the
 * {@link ImmutableDb}); the defect is that #157 resets the UTxO sink to the snapshot and the follow
 * then re-fetches [snapshot, tip] from the network. {@link SettledSinkReplay} closes the gap by
 * folding the local durable chain [snapshot, tip] through the follow sink before the follow starts —
 * the snapshot-path analog of {@link FromGenesisCertStateReplay} (#117), fold-only, idempotent per
 * point, memory-bounded.
 */
final class SettledSinkReplayTest {

  private static final int NET = 0;

  // ---- level 1: the driver semantics over a recording sink ---------------------------------------

  /** A sink recording applied slots, mirroring the production idempotency guard. */
  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();
    LedgerPoint at;

    RecordingSink(LedgerPoint base) {
      this.at = base;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (at != null && point.slot() <= at.slot()) {
        return; // idempotent per point — the follow re-applying the tail must not double-fold
      }
      applied.add(point.slot());
      at = point;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(slot -> slot > point.slot());
      at = point;
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.ofNullable(at);
    }
  }

  private static byte[] hashOf(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  /** Add a chain-linked block whose stored body is a bare Conway block (what the follow stores). */
  private static void addLinked(ChainDb db, int n, long slot) {
    byte[] prev = db.tip().map(ImmutableDb.StoredBlock::hash).orElse(new byte[0]);
    db.addBlock(
        new ChainDb.Block(n, slot, hashOf(n), prev, new byte[] {(byte) n}, conwayBlockNoTx()));
  }

  @Test
  void replaysTheLocalSettledResidueAboveTheSnapshotOnly(@TempDir Path dir) {
    // The live scenario in miniature: a snapshot at slot 100, a local chain [101..105] the prior run
    // settled, and the sink reset to the snapshot. The replay must fold ONLY the above-snapshot
    // blocks (101..105), advancing the sink to the chain-store tip — so the follow resumes at the tip.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      LedgerPoint snapshot = new LedgerPoint(100L, hashOf(0));
      // The chain store's block 0 IS the snapshot's successor (slot 101); blocks 0..4 => slots 101..105.
      for (int n = 0; n < 5; n++) {
        addLinked(db, n, 101L + n);
      }
      RecordingSink sink = new RecordingSink(snapshot); // reset to the snapshot (the #157 fresh-fold)

      long folded = SettledSinkReplay.rebuild(db, sink, snapshot);

      assertEquals(5L, folded, "every above-snapshot local block is folded from disk");
      assertEquals(
          List.of(101L, 102L, 103L, 104L, 105L),
          sink.applied,
          "the residue is folded IN CHAIN ORDER (no network fetch)");
      assertEquals(
          Optional.of(105L),
          sink.appliedPoint().map(LedgerPoint::slot),
          "the sink now sits at the chain-store tip — the follow resumes at the tip, not the snapshot");
    }
  }

  /**
   * Runs {@code body} and returns the {@code [replay-summary]} lines the replay drivers logged.
   * BeanLoggerFinder routes System.Logger INFO to stdout, so read the stream.
   */
  private static List<String> summaryLinesOf(Runnable body) {
    java.io.PrintStream oldOut = System.out;
    java.io.PrintStream oldErr = System.err;
    java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
    java.io.PrintStream capture =
        new java.io.PrintStream(buf, true, java.nio.charset.StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    try {
      body.run();
    } finally {
      System.setOut(oldOut);
      System.setErr(oldErr);
    }
    return Arrays.stream(buf.toString(java.nio.charset.StandardCharsets.UTF_8).split("\n"))
        .filter(l -> l.contains("[replay-summary]"))
        .toList();
  }

  @Test
  void serialReplayPrintsOneSummaryLineWithTheBlockCount(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      LedgerPoint snapshot = new LedgerPoint(100L, hashOf(0));
      for (int n = 0; n < 5; n++) {
        addLinked(db, n, 101L + n);
      }
      List<String> lines =
          summaryLinesOf(
              () -> SettledSinkReplay.rebuild(db, new RecordingSink(snapshot), snapshot));
      assertEquals(1, lines.size(), "one summary line per replay: " + lines);
      assertTrue(lines.get(0).contains("driver=serial blocks=5 wall="), lines.get(0));
      assertTrue(lines.get(0).contains("blocks/s="), lines.get(0));
    }
  }

  @Test
  void parallelReplayPrintsOneSummaryLineWithTheBlockCount(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      LedgerPoint snapshot = new LedgerPoint(100L, hashOf(0));
      for (int n = 0; n < 5; n++) {
        addLinked(db, n, 101L + n);
      }
      List<String> lines =
          summaryLinesOf(
              () -> ParallelSettledReplay.rebuild(db, new RecordingSink(snapshot), snapshot));
      assertEquals(1, lines.size(), "one summary line per replay: " + lines);
      assertTrue(lines.get(0).contains("driver=parallel blocks=5 wall="), lines.get(0));
    }
  }

  @Test
  void bothDriversRefuseNullTimers(@TempDir Path dir) {
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      LedgerPoint snapshot = new LedgerPoint(100L, hashOf(0));
      addLinked(db, 0, 101L);
      org.junit.jupiter.api.Assertions.assertThrows(
          NullPointerException.class,
          () -> SettledSinkReplay.rebuild(db, new RecordingSink(snapshot), snapshot, null));
      org.junit.jupiter.api.Assertions.assertThrows(
          NullPointerException.class,
          () -> ParallelSettledReplay.rebuild(db, new RecordingSink(snapshot), snapshot, null));
    }
  }

  @Test
  void summaryLineGivesTheRate() {
    assertEquals(
        "[replay-summary] driver=serial blocks=300000 wall=1200.0s blocks/s=250.0",
        SettledSinkReplay.summaryLine("serial", 300_000L, 1_200_000_000_000L));
  }

  @Test
  void foldsNothingWhenTheSinkIsAlreadyAtTheTip(@TempDir Path dir) {
    // NEGATIVE: a pure relay (or an already-caught-up sink) resumed near the tip — there is no
    // residue to replay, so the driver is a no-op (it must never rewind or re-fold).
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      for (int n = 0; n < 5; n++) {
        addLinked(db, n, 101L + n);
      }
      LedgerPoint atTip = new LedgerPoint(105L, hashOf(4));
      RecordingSink sink = new RecordingSink(atTip);

      long folded = SettledSinkReplay.rebuild(db, sink, atTip);

      assertEquals(0L, folded, "nothing above the sink's point to replay");
      assertTrue(sink.applied.isEmpty(), "no block re-folded; the sink stays at the tip");
    }
  }

  @Test
  void emptyChainFoldsNothing(@TempDir Path dir) {
    // NEGATIVE: a fresh snapshot boot with no prior settled chain — the replay is a no-op and the
    // live follow fetches [snapshot, tip] from the network as before (turbo territory).
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      LedgerPoint snapshot = new LedgerPoint(100L, hashOf(0));
      RecordingSink sink = new RecordingSink(snapshot);
      assertEquals(0L, SettledSinkReplay.rebuild(db, sink, snapshot), "empty store folds nothing");
    }
  }

  // ---- level 2: byte-exact UTxO parity with the serial (network) fold ----------------------------

  @Test
  void localReplayYieldsTheSameUtxoAsTheSerialFold(@TempDir Path dir) throws Exception {
    // The correctness gate: the LOCAL-disk replay must land the SAME UTxO the network re-follow would
    // (a serial per-block apply). We build the same three-block chain on disk, then (a) apply it
    // serially into a control view and (b) reset a second view to the snapshot and drive it through
    // SettledSinkReplay — and assert the two live views are identical.
    byte[] fundingOut = conwayTxOut(enterpriseAddr(1), 9_489_000_000L);
    LedgerPoint snapshot = new LedgerPoint(100, hashFor(0));

    Transaction.Input funding = new Transaction.Input(txid(0xAA), 0);
    byte[] outA0 = conwayTxOut(enterpriseAddr(9), 1_000_000);
    byte[] bodyA = txBody(List.of(funding), List.of(outA0));
    byte[] txIdA = com.zw3rk.bean.ledger.conway.ConwayTx.txId(bodyA);
    Transaction.Input a0 = new Transaction.Input(txIdA, 0);
    byte[] outB0 = conwayTxOut(enterpriseAddr(10), 400_000);
    byte[] bodyB = txBody(List.of(a0), List.of(outB0));
    byte[] txIdB = com.zw3rk.bean.ledger.conway.ConwayTx.txId(bodyB);

    Transaction.Input b0 = new Transaction.Input(txIdB, 0);

    // (a) CONTROL: the serial fold (what a network re-follow produces), applied block by block. The
    // live view is lookup-only (get/containsKey — no enumeration), so parity is probed per input.
    boolean serialHasFunding;
    boolean serialHasA0;
    boolean serialHasB0;
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("s-base"),
                List.of(new RawUtxoStore.Entry(txid(0xAA), 0, fundingOut)).iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("s-overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm serial = new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
      serial.applyBlock(new LedgerPoint(101, hashFor(1)), conwayBlockWithTx(bodyA));
      serial.applyBlock(new LedgerPoint(102, hashFor(2)), conwayBlockWithTx(bodyB));
      serialHasFunding = serial.liveView().containsKey(funding);
      serialHasA0 = serial.liveView().containsKey(a0);
      serialHasB0 = serial.liveView().containsKey(b0);
    }
    // Hand-computed ground truth (synthetic truth in place of an oracle): A spends the funding
    // and creates A0; B spends A0 and creates B0. So funding + A0 are spent, only B0 is live.
    assertFalse(serialHasFunding, "control: funding spent by A");
    assertFalse(serialHasA0, "control: A0 spent by B");
    assertTrue(serialHasB0, "control: B0 live");

    // (b) FAST RESTART: the local settled chain on disk + the sink reset to the snapshot, driven
    // through the replay.
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("r-base"),
                List.of(new RawUtxoStore.Entry(txid(0xAA), 0, fundingOut)).iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("r-overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
        ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("r-immutable")), 2160)) {
      // The durable chain [snapshot+1 ..] a prior run settled: block 0 @ slot 101, block 1 @ slot 102.
      db.addBlock(new ChainDb.Block(0, 101, hashFor(1), hashFor(0), bareHeader(), conwayBlockWithTx(bodyA)));
      db.addBlock(new ChainDb.Block(1, 102, hashFor(2), hashFor(1), bareHeader(), conwayBlockWithTx(bodyB)));

      SnapshotUtxoLsm restarted =
          new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null);
      long folded = SettledSinkReplay.rebuild(db, restarted, snapshot);

      assertEquals(2L, folded, "both settled blocks replayed from local disk");
      Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> restartedView =
          restarted.liveView();
      // The local-disk replay must land the SAME UTxO the serial network fold produces.
      assertEquals(
          serialHasFunding,
          restartedView.containsKey(funding),
          "funding-input liveness must match the serial fold (spent by block A)");
      assertEquals(
          serialHasA0, restartedView.containsKey(a0), "A0 liveness must match the serial fold");
      assertEquals(
          serialHasB0, restartedView.containsKey(b0), "B0 liveness must match the serial fold");
      assertFalse(restartedView.containsKey(funding), "the base funding input was spent by block A");
      assertFalse(restartedView.containsKey(a0), "A0 was spent by block B");
      assertTrue(restartedView.containsKey(b0), "B0 is live");
      assertEquals(
          Optional.of(102L),
          restarted.currentPoint() == null
              ? Optional.empty()
              : Optional.of(restarted.currentPoint().slot()),
          "the sink advanced to the settled tip — the follow resumes there, no [snapshot,tip] re-fetch");
    }
  }

  // ---- level 3: byte-exact σ (stake distribution) parity with the serial fold -------------------

  @Test
  void localReplayYieldsTheSameSigmaAsTheSerialFold(@TempDir Path dir) {
    // The #157 correctness gate: the local replay must land the SAME σ / pool state the network
    // re-follow would — folding the historical pool-registration + delegation certs (the exact
    // wedge #157 exists to prevent). We (a) serially fold [101,102] into a control tracker, and (b)
    // reset a second tracker to the snapshot and drive it through SettledSinkReplay — asserting the
    // pool registration and its delegated σ match. A below-snapshot block is included to prove the
    // resumeFrom filter skips it (an older snapshot's residue is never re-folded).
    byte[] poolId = fill(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);
    byte[] cred = fill(28, 0x55);
    byte[] regBlock =
        conwayBlockWithTxs(
            poolRegBody(poolId, fill(32, 0x01)), // register P
            bodyWithOutput(baseAddress(0x55), 100L), // fund credential C with 100
            delegationBody(cred, poolId)); // delegate C → P
    byte[] plainBlock = conwayBlockWithTxs(); // a later certless "tip" block

    // (a) CONTROL: the serial fold from the snapshot forward (what the network re-follow produces).
    LedgerStateTracker serial = new LedgerStateTracker();
    serial.applyBlock(new LedgerPoint(101, hashOf(1)), regBlock);
    serial.applyBlock(new LedgerPoint(102, hashOf(2)), plainBlock);
    assertTrue(serial.isPoolRegistered(poolHex), "control: pool registered by the serial fold");
    long serialSigma = serial.liveDelegatedStake(poolHex);
    assertEquals(100L, serialSigma, "control: σ numerator = the funded+delegated stake");

    // (b) FAST RESTART: a durable chain with a BELOW-snapshot block (slot 50, must be skipped) then
    // the [101,102] residue; a tracker reset to the snapshot; driven through the replay.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      byte[] belowBody =
          conwayBlockWithTxs(poolRegBody(fill(28, 0xBB), fill(32, 0x02))); // a DIFFERENT pool
      db.addBlock(new ChainDb.Block(0, 50, hashOf(9), new byte[0], bareHeader(), belowBody));
      db.addBlock(new ChainDb.Block(1, 101, hashOf(1), hashOf(9), bareHeader(), regBlock));
      db.addBlock(new ChainDb.Block(2, 102, hashOf(2), hashOf(1), bareHeader(), plainBlock));

      LedgerPoint snapshot = new LedgerPoint(100L, hashOf(0)); // the sink was reset here (#157)
      LedgerStateTracker restarted = new LedgerStateTracker();
      // The driver's resumeFrom filter (slot > 100) skips the below-snapshot slot-50 block, so the
      // tracker (fresh, at genesis) folds only the residue [101,102] — the same blocks the serial
      // control folded, hence byte-identical σ.
      long folded = SettledSinkReplay.rebuild(db, restarted, snapshot);

      assertEquals(2L, folded, "only the two above-snapshot blocks are folded; the slot-50 is skipped");
      assertTrue(restarted.isPoolRegistered(poolHex), "the historical pool-reg is rebuilt from disk");
      assertEquals(
          serialSigma,
          restarted.liveDelegatedStake(poolHex),
          "the local-disk replay lands byte-identical σ to the serial network fold (#157 preserved)");
      assertFalse(
          restarted.isPoolRegistered(HEX.formatHex(fill(28, 0xBB))),
          "the below-snapshot block's pool-reg was NOT folded — the resumeFrom filter skipped it");
    }
  }

  // ---- fixtures (Regression_wp11 + FromGenesisCertStateReplay patterns) ---------------------------

  private static final java.util.HexFormat HEX = java.util.HexFormat.of();

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** transaction_body { 0: inputs, 4: certs [ (2, [0, staker], poolId) ] } — a stake delegation. */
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

  /** transaction_body { 0: inputs, 4: certs [ (3, op, vrf, …) ] } — a pool registration. */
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

  /** A CIP-19 base address (testnet): header 0x00 ‖ 28 payment ‖ 28 stake = {@code stakeByte}. */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  /** transaction_body { 0: inputs, 1: [ {0: addr, 1: coin} ], 2: fee } — one ada-only output. */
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

  /** A raw Conway block [7, [header, [tx_bodies…], [{}], {}, []]] carrying the given tx bodies. */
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

  /** A raw Conway block [7, [header, [tx_body], [{}], {}, []]] carrying one transaction. */
  private static byte[] conwayBlockWithTx(byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(1)
        .writeEncoded(txBody)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  /** A raw Conway block carrying no transactions (a plain link block for the driver-level tests). */
  private static byte[] conwayBlockNoTx() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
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

  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0); // fee (D-BODYREQ: a required key)
    return w.toByteArray();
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
