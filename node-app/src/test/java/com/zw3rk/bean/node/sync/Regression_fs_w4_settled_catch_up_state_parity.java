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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.SettledCatchUpWiring;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream W4, the state parity of the stage with the production composition: a UTxO sink that is
 * the multi-fork sink over the LSM, and the stake tracker. Architect probe 3
 * (lode/plan/2026-10-07-fast-sync-node-default.md, section 3.3) as a regression, with the other
 * cases the plan lists: a span longer than the fold window, a follower rollback of fewer than k
 * blocks into the stored span, and a crash and resume.
 *
 * <p>The state a conventional catch-up reaches is every block through the composed sink. The stage
 * must leave the same state after the follower's next block, and after a rollback into the span.
 */
final class Regression_fs_w4_settled_catch_up_state_parity {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  private static final byte[] SNAPSHOT_HASH = SyntheticConwayChain.filled(32, 0xB0);
  private static final LedgerPoint SNAPSHOT = new LedgerPoint(100, SNAPSHOT_HASH);
  private static final int WINDOW = 16;

  /** The production composition over a one-output base. */
  private record Composed(
      SnapshotUtxoLsm lsm, LedgerStateTracker tracker, BlockSink sink, AutoCloseable[] toClose) {

    static Composed open(Path dir, Transaction.Input funding, byte[] fundingOut) throws Exception {
      RawUtxoStore base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(new RawUtxoStore.Entry(funding.txId(), 0, fundingOut)).iterator());
      LsmUtxoStore overlay =
          LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, base, overlay, SNAPSHOT, WINDOW, 8, null);
      MultiForkUtxo forks = new MultiForkUtxo(lsm.settledBacking(), "main");
      MultiForkUtxoSink utxoSink = new MultiForkUtxoSink(forks, "main", lsm, SNAPSHOT, WINDOW, 8);
      LedgerStateTracker tracker = new LedgerStateTracker();
      return new Composed(
          lsm,
          tracker,
          new CompositeBlockSink(List.of(utxoSink, tracker)),
          new AutoCloseable[] {overlay, base});
    }

    void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }

    String observe(List<Transaction.Input> outputs, byte[] poolId) {
      StringBuilder live = new StringBuilder();
      for (Transaction.Input in : outputs) {
        live.append(lsm.liveView().containsKey(in) ? '1' : '0');
      }
      String poolHex = HEX.formatHex(poolId);
      return "live="
          + live
          + " poolRegistered="
          + tracker.isPoolRegistered(poolHex)
          + " delegatedStake="
          + tracker.liveDelegatedStake(poolHex);
    }
  }

  /** A chain of blocks over one funding output: b1 registers a pool and delegates; then spends. */
  private static final class Scenario {
    final byte[] fundingOut = conwayTxOut(enterpriseAddr(1), 9_489_000_000L);
    final Transaction.Input funding = new Transaction.Input(fill(32, 0xAA), 0);
    final byte[] poolId = fill(28, 0xAA);
    final byte[] cred = fill(28, 0x55);
    final List<Transaction.Input> outputs = new ArrayList<>(List.of(funding));
    final List<byte[]> blocks = new ArrayList<>();

    /** b1 (pool + delegation) and then {@code spends} blocks, each spending the previous output. */
    Scenario(int spends) {
      byte[] prev = SNAPSHOT_HASH;
      byte[] b1 =
          block(
              0,
              101,
              prev,
              poolRegBody(poolId, fill(32, 0x01)),
              bodyWithOutput(baseAddress(0x55), 100L),
              delegationBody(cred, poolId));
      blocks.add(b1);
      prev = SyntheticConwayChain.hashOf(b1);
      Transaction.Input cursor = funding;
      for (int i = 0; i < spends; i++) {
        byte[] body =
            txBody(List.of(cursor), List.of(conwayTxOut(enterpriseAddr(10 + i), 1_000_000 - i)));
        Transaction.Input out = new Transaction.Input(ConwayTx.txId(body), 0);
        outputs.add(out);
        byte[] b = block(i + 1, 102 + i, prev, body);
        blocks.add(b);
        prev = SyntheticConwayChain.hashOf(b);
        cursor = out;
      }
    }
  }

  private static String conventional(Path dir, Scenario s, List<byte[]> through) throws Exception {
    Composed c = Composed.open(dir.resolve("conventional"), s.funding, s.fundingOut);
    for (byte[] b : through) {
      c.sink().applyBlock(pointOf(b), b);
    }
    String state = c.observe(s.outputs, s.poolId);
    c.close();
    return state;
  }

  private static SettledCatchUpStore storeOver(ChainDb chainDb, BlockSink sink, Point snapshot) {
    return new SettledCatchUpStore(
        chainDb,
        snapshot,
        new SettledCatchUpStore.Checks(
            null, null, null, SettledCatchUpWiring.applier(chainDb, sink)),
        p -> true,
        () -> null,
        () -> {});
  }

  private static ChainDb chainDb(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  @Test
  void stageThenTheFollowersNextBlockLeavesTheConventionalState(@TempDir Path dir)
      throws Exception {
    // Probe 3 as a regression: bulk store through the follower's own store-then-fold, then the
    // follower applies the next block. UTxO liveness, pool registration and delegated stake equal
    // the conventional catch-up.
    Scenario s = new Scenario(3);
    List<byte[]> span = s.blocks.subList(0, 3);
    String expected = conventional(dir, s, s.blocks);
    Composed c = Composed.open(dir.resolve("stage"), s.funding, s.fundingOut);
    try (ChainDb db = chainDb(dir)) {
      storeOver(db, c.sink(), Point.at(100, SNAPSHOT_HASH)).applyAndStore(span);
      assertEquals(
          HEX.formatHex(SyntheticConwayChain.hashOf(span.get(2))),
          HEX.formatHex(db.tip().orElseThrow().hash()),
          "the ChainDb tip is the handoff block");
      assertEquals(
          pointOf(span.get(2)).slot(),
          c.sink().appliedPoint().orElseThrow().slot(),
          "sink at the handoff");
      byte[] next = s.blocks.get(3);
      c.sink().applyBlock(pointOf(next), next);
      assertEquals(expected, c.observe(s.outputs, s.poolId));
      assertTrue(expected.contains("poolRegistered=true"), expected);
    }
    c.close();
  }

  @Test
  void aSpanLongerThanTheFoldWindowKeepsUtxoParity(@TempDir Path dir) throws Exception {
    Scenario s = new Scenario(3 * WINDOW + 5);
    String expected = conventional(dir, s, s.blocks);
    Composed c = Composed.open(dir.resolve("stage"), s.funding, s.fundingOut);
    try (ChainDb db = chainDb(dir)) {
      SettledCatchUpStore store = storeOver(db, c.sink(), Point.at(100, SNAPSHOT_HASH));
      List<byte[]> all = s.blocks;
      int cut = all.size() - 1;
      for (int from = 0; from < cut; from += 7) {
        store.applyAndStore(all.subList(from, Math.min(cut, from + 7)));
      }
      byte[] next = all.get(cut);
      c.sink().applyBlock(pointOf(next), next);
      assertEquals(expected, c.observe(s.outputs, s.poolId));
    }
    c.close();
  }

  @Test
  void aFollowerRollbackOfFewerThanKBlocksIntoTheStoredSpanGivesTheConventionalState(
      @TempDir Path dir) throws Exception {
    Scenario s = new Scenario(6);
    List<byte[]> span = s.blocks.subList(0, 6); // b1 .. b6 stored by the stage
    // The follower rolls back two blocks into the span and takes a fork block without a spend.
    byte[] parent = s.blocks.get(3);
    byte[] fork = block(4, 190, SyntheticConwayChain.hashOf(parent));
    List<byte[]> forkChain = new ArrayList<>(s.blocks.subList(0, 4));
    forkChain.add(fork);
    String expected = conventional(dir, s, forkChain);
    Composed c = Composed.open(dir.resolve("stage"), s.funding, s.fundingOut);
    try (ChainDb db = chainDb(dir)) {
      storeOver(db, c.sink(), Point.at(100, SNAPSHOT_HASH)).applyAndStore(span);
      LedgerPoint back = pointOf(parent);
      db.rollbackTo(back.hash());
      c.sink().rollbackTo(back);
      assertTrue(db.addBlock(chainBlock(fork)), "the fork block extends the rolled-back store");
      c.sink().applyBlock(pointOf(fork), fork);
      assertEquals(expected, c.observe(s.outputs, s.poolId));
    }
    c.close();
  }

  // Limit: the in-memory sink survives the simulated crash, so this is not a restart through the
  // boot replay. Workstream W3 (review R4) owns the parity run that restarts on the production
  // composition; the stage's own guard (sink point equals store tip) covers the gap in between.
  @Test
  void crashAndResumeEqualsTheUninterruptedRun(@TempDir Path dir) throws Exception {
    Scenario s = new Scenario(9);
    String expected = conventional(dir, s, s.blocks);
    Composed c = Composed.open(dir.resolve("stage"), s.funding, s.fundingOut);
    try (ChainDb db = chainDb(dir)) {
      Point snapshot = Point.at(100, SNAPSHOT_HASH);
      storeOver(db, c.sink(), snapshot).applyAndStore(s.blocks.subList(0, 4));
      // The process restarts: a new store over the same ChainDb resumes at its tip.
      SettledCatchUpStore resumed = storeOver(db, c.sink(), snapshot);
      assertEquals(
          HEX.formatHex(SyntheticConwayChain.hashOf(s.blocks.get(3))),
          HEX.formatHex(resumed.resumePoint().orElseThrow().hash()));
      resumed.applyAndStore(s.blocks.subList(4, s.blocks.size()));
      assertEquals(expected, c.observe(s.outputs, s.poolId));
    }
    c.close();
  }

  @Test
  void aSinkBehindTheStoreAtStageStartIsRefusedAndNothingIsStored(@TempDir Path dir)
      throws Exception {
    // Plan 3.4, row "Composed sink": appliedPoint() must equal the store's resume point before the
    // first store. The boot replay is stop-on-failure, so the sink can trail the ChainDb tip (the
    // multi-peer follower heals that; the stage folds over the gap and a spent output is live
    // again, the V6 class). The store holds b1..b4; the sink folded b1..b2 only.
    Scenario s = new Scenario(9);
    Composed c = Composed.open(dir.resolve("stage"), s.funding, s.fundingOut);
    try (ChainDb db = chainDb(dir)) {
      for (int i = 0; i < 4; i++) {
        assertTrue(db.addBlock(chainBlock(s.blocks.get(i))), "store b" + (i + 1));
      }
      for (int i = 0; i < 2; i++) {
        c.sink().applyBlock(pointOf(s.blocks.get(i)), s.blocks.get(i));
      }
      String before = c.observe(s.outputs, s.poolId);
      SettledCatchUpStore store = storeOver(db, c.sink(), Point.at(100, SNAPSHOT_HASH));
      SettledCatchUpStore.Refusal refused =
          org.junit.jupiter.api.Assertions.assertThrows(
              SettledCatchUpStore.Refusal.class,
              () -> store.applyAndStore(s.blocks.subList(4, s.blocks.size())));
      assertEquals("sink_not_at_store", refused.reason());
      assertEquals(0, store.storedBlocks(), "nothing was stored or folded");
      assertEquals(3L, db.tip().orElseThrow().blockNo(), "the store tip did not move");
      assertEquals(before, c.observe(s.outputs, s.poolId), "the sink did not move");
    }
    c.close();
  }

  @Test
  void aBlockNumberThatIsNotTheParentsPlusOneIsRefusedAndNothingOfTheBatchIsStored(
      @TempDir Path dir) throws Exception {
    // A-HIGH-03: the follower's header intake (CandidateFragment.extend) refuses a header whose
    // block number is not parent + 1 (ChainExtension.isExtension with requireExactBlockNo, as the
    // parent is positioned). The stage applies the same rule, not a hash-link comparison alone.
    Scenario s = new Scenario(1);
    byte[] b1 = s.blocks.get(0); // block number 0, slot 101
    byte[] jump = block(1_000_000, 150, SyntheticConwayChain.hashOf(b1));
    Composed c = Composed.open(dir.resolve("stage"), s.funding, s.fundingOut);
    try (ChainDb db = chainDb(dir)) {
      SettledCatchUpStore store = storeOver(db, c.sink(), Point.at(100, SNAPSHOT_HASH));
      SettledCatchUpStore.Refusal refused =
          org.junit.jupiter.api.Assertions.assertThrows(
              SettledCatchUpStore.Refusal.class, () -> store.applyAndStore(List.of(b1, jump)));
      assertEquals(SettledCatchUpMetrics.Reason.CHAIN_LINK, refused.reason());
      assertTrue(db.tip().isEmpty(), "nothing of the batch was stored");
      assertEquals(1, store.chainLinkViolations());
    }
    c.close();
  }

  @Test
  void aBlockNumberJumpOntoTheSnapshotPointIsNotJudgedAndTheNextOneIsExact(@TempDir Path dir)
      throws Exception {
    // The snapshot point has no authoritative block number here (hash only), so the first block
    // links by hash; every later block must be exactly parent + 1.
    Scenario s = new Scenario(2);
    Composed c = Composed.open(dir.resolve("stage"), s.funding, s.fundingOut);
    try (ChainDb db = chainDb(dir)) {
      SettledCatchUpStore store = storeOver(db, c.sink(), Point.at(100, SNAPSHOT_HASH));
      store.applyAndStore(s.blocks);
      assertEquals(3, store.storedBlocks());
    }
    c.close();
  }

  private static ChainDb.Block chainBlock(byte[] eraTaggedBlock) {
    com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint p = headerPoint(eraTaggedBlock);
    byte[] ns8 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(com.zw3rk.bean.network.protocols.era.Era.CONWAY.telescopeIndex())
            .writeCborInCbor(bareHeader(eraTaggedBlock))
            .toByteArray();
    return new ChainDb.Block(
        p.blockNo(), p.slot(), p.headerHash(), p.prevHash(), ns8, eraTaggedBlock);
  }

  private static byte[] bareHeader(byte[] eraTaggedBlock) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(
            java.lang.foreign.MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader();
    return r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
  }

  private static com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint headerPoint(
      byte[] eraTaggedBlock) {
    return com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint.fromSegwitHeader(
        7, bareHeader(eraTaggedBlock));
  }

  // ── fixtures (copied from ParallelSettledReplayTest; linked headers from SyntheticConwayChain)
  // ──

  private static LedgerPoint pointOf(byte[] eraTaggedBlock) {
    return new LedgerPoint(slotOf(eraTaggedBlock), SyntheticConwayChain.hashOf(eraTaggedBlock));
  }

  private static long slotOf(byte[] eraTaggedBlock) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(
            java.lang.foreign.MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    int arm = (int) r.readUInt();
    r.readArrayHeader();
    byte[] hdr = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    return com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint.fromSegwitHeader(arm, hdr)
        .slot();
  }

  private static byte[] block(long blockNo, long slot, byte[] prevHash, byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(
                SyntheticConwayChain.header(
                    blockNo, slot, prevHash, 0x30 + (int) blockNo, ISSUER, 3))
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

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
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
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
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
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

  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0);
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
}
