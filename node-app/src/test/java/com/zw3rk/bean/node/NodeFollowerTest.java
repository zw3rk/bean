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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.bench.RecordingStageTimer;
import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The follow loop's rollback→storage wiring (H-6): a RollBackward rewinds the chain DB. */
final class NodeFollowerTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * AD22 (-): a RollBackward carries the peer's current tip, so the tracked tip FOLLOWS it down; a
   * RollForward only ever raises the high-water mark (+, regression).
   */
  @Test
  void ad22TheTrackedPeerTipFollowsARollBackwardDownAndARollForwardUp() {
    Tip peer = new Tip(Point.at(10, filled(32, 0x11)), 7);
    assertEquals(
        7L,
        NodeFollower.peerTipAfter(
            100L, new ChainSyncMessage.RollBackward(Point.at(5, filled(32, 0x22)), peer)),
        "a downward reorg lowers the mark to the peer's advertised tip");
    assertEquals(
        100L,
        NodeFollower.peerTipAfter(
            100L, new ChainSyncMessage.RollForward(new byte[] {0x01}, peer)),
        "a roll-forward at a lower tip never lowers the mark");
    assertEquals(
        120L,
        NodeFollower.peerTipAfter(
            100L,
            new ChainSyncMessage.RollForward(
                new byte[] {0x01}, new Tip(Point.at(11, filled(32, 0x33)), 120))));
  }

  @Test
  void rollBackToRewindsTheChainDbToThePoint(@TempDir Path dir) {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] h1 = filled(32, 0x11);
    byte[] h2 = filled(32, 0x22);
    assertTrue(
        chainDb.addBlock(
            new ChainDb.Block(1, 10, h1, new byte[0], filled(4, 0x01), filled(8, 0xAA))));
    assertTrue(
        chainDb.addBlock(new ChainDb.Block(2, 20, h2, h1, filled(4, 0x02), filled(8, 0xBB))));
    assertArrayEquals(h2, chainDb.tip().orElseThrow().hash());

    // A RollBackward to h1's point rewinds the store to h1, dropping h2 (the one-shot follower
    // simply ignored RollBackward, so its store could never reflect a reorg).
    assertTrue(NodeFollower.rollBackTo(chainDb, Point.at(10, h1)), "rolls the chain DB back to h1");
    assertArrayEquals(h1, chainDb.tip().orElseThrow().hash(), "tip rewound to h1; h2 dropped");

    // A rollback to origin (a reorg below the whole stored chain) is declined, not silently lost.
    assertFalse(NodeFollower.rollBackTo(chainDb, Point.ORIGIN));
    chainDb.close();
  }

  /**
   * Regression: a block whose ledger apply fails (e.g. a transiently-truncated block-fetch) must
   * NOT be left persisted. Otherwise the follower resumes from the advanced ChainDb tip — past the
   * block — and its UTxOs are dropped from the overlay forever (the observed "missing UTxO" bug).
   * The block must stay un-persisted so it is re-fetched and re-applied.
   */
  @Test
  void aFailedLedgerApplyDoesNotAdvanceTheChainTip(@TempDir Path dir) {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] h1 = filled(32, 0x11);
    byte[] h2 = filled(32, 0x22);
    assertTrue(
        chainDb.addBlock(
            new ChainDb.Block(1, 10, h1, new byte[0], filled(4, 0x01), filled(8, 0xAA))));

    ChainDb.Block b2 = new ChainDb.Block(2, 20, h2, h1, filled(4, 0x02), filled(8, 0xBB));
    BlockSink failingLedger =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {
            throw new RuntimeException("transient block-decode failure");
          }

          @Override
          public void rollbackTo(LedgerPoint point) {}
        };

    assertThrows(
        RuntimeException.class,
        () ->
            NodeFollower.persistFollowedBlock(
                chainDb, failingLedger, new LedgerPoint(20, h2), b2, filled(8, 0xBB)));
    assertArrayEquals(
        h1,
        chainDb.tip().orElseThrow().hash(),
        "tip must stay at h1; a block whose ledger apply failed must not advance the chain");
    chainDb.close();
  }

  /**
   * Regression (N2N-10b): a block that does NOT link to our tip must not be applied to the ledger.
   * The roll-forward path used to call {@code ledger.applyBlock} before {@code chainDb.addBlock}
   * and discard addBlock's boolean — so a non-linking block (which a buggy or hostile peer can send
   * as a RollForward) mutated the live UTxO while the ChainDb refused it, desyncing the two
   * permanently. Apply must be gated on linkage.
   */
  @Test
  void aNonLinkingBlockDoesNotMutateTheLedger(@TempDir Path dir) {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] h1 = filled(32, 0x11);
    assertTrue(
        chainDb.addBlock(
            new ChainDb.Block(1, 10, h1, new byte[0], filled(4, 0x01), filled(8, 0xAA))));

    byte[] wrongPrev = filled(32, 0x99); // does NOT match the current tip h1
    byte[] h2 = filled(32, 0x22);
    ChainDb.Block nonLinking =
        new ChainDb.Block(2, 20, h2, wrongPrev, filled(4, 0x02), filled(8, 0xBB));
    boolean[] applied = {false};
    BlockSink recordingLedger =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {
            applied[0] = true;
          }

          @Override
          public void rollbackTo(LedgerPoint point) {}
        };

    NodeFollower.persistFollowedBlock(
        chainDb, recordingLedger, new LedgerPoint(20, h2), nonLinking, filled(8, 0xBB));

    assertFalse(applied[0], "a non-linking block must not be applied to the ledger");
    assertArrayEquals(
        h1,
        chainDb.tip().orElseThrow().hash(),
        "tip stays at h1; the non-linking block is dropped");
    chainDb.close();
  }

  /**
   * A block ALREADY in our chain (chainDb.addBlock returns false, but chainDb.get finds it) must
   * still be applied to the ledger. This is the fresh-Mithril-snapshot path: the ledger/UTxO
   * snapshot lags the immutable tip, so the catch-up re-follows blocks the chain store already
   * holds — and they MUST advance the UTxO overlay to the immutable tip. The prior addBlock-gated
   * behaviour skipped them, so every spend of an output created in that gap failed "input not
   * found" / "no Plutus script found (tag=SPEND)", cascading into phase-2 "Encountered error term",
   * wrong execution budgets, and phase-1 ExtraneousScriptWitnesses on a clean PV11 soak. applyBlock
   * is idempotent on the overlay point, so re-following never double-applies.
   */
  @Test
  void aBlockAlreadyInOurChainIsStillAppliedToTheLedger(@TempDir Path dir) {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] h1 = filled(32, 0x11);
    assertTrue(
        chainDb.addBlock(
            new ChainDb.Block(1, 10, h1, new byte[0], filled(4, 0x01), filled(8, 0xAA))));
    byte[] h2 = filled(32, 0x22);
    ChainDb.Block b2 = new ChainDb.Block(2, 20, h2, h1, filled(4, 0x02), filled(8, 0xBB));
    assertTrue(chainDb.addBlock(b2)); // b2 is now in our chain (the tip)

    // Re-follow b2: it links to h1, not the current tip h2, so addBlock returns false — but b2 IS
    // in our chain, so it must still advance the ledger/UTxO overlay (the immutable-ahead gap).
    boolean[] applied = {false};
    BlockSink recordingLedger =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] rawBlock) {
            applied[0] = true;
          }

          @Override
          public void rollbackTo(LedgerPoint point) {}
        };
    NodeFollower.persistFollowedBlock(
        chainDb, recordingLedger, new LedgerPoint(20, h2), b2, filled(8, 0xBB));
    assertTrue(
        applied[0],
        "a block already in our chain (immutable ahead of the overlay) must still apply to the"
            + " ledger");
    chainDb.close();
  }

  /**
   * Following a block must prune the mempool of the transactions it confirms. Without this, an
   * admitted transaction sits in the mempool forever, tombstoning its inputs — so a wallet that
   * re-selects an already-spent UTxO is told "input not found" on every retry.
   */
  @Test
  void followingABlockPrunesItsTransactionsFromTheMempool() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    byte[] txId = Blake2b.hash256(new byte[] {1});
    Transaction tx =
        new Transaction(txId, List.of(new Transaction.Input(filled(32, 0x0A), 0)), List.of(), 0);
    // HC29: held as decoded from its bytes; the block below confirms that same transaction.
    Mempool.Tx held = MempoolTxs.of(tx);
    assertTrue(mempool.add(held), "tx admitted");
    assertEquals(1, mempool.size());

    // A block that confirms this transaction (same tx id) is adopted; the mempool must drop it.
    ConwayBlockBody block =
        new ConwayBlockBody(
            List.of(
                new ConwayBlockBody.BlockTransaction(
                    held.transaction(),
                    filled(10, 0),
                    new WitnessSet(List.of()),
                    filled(10, 0),
                    null,
                    true)));
    mempool.setCurrentSlot(31L); // as adoptDecodedBlock does before the prune
    NodeFollower.pruneMempool(mempool, block, 31L);

    assertEquals(0, mempool.size(), "the confirmed transaction is pruned");
    assertFalse(mempool.hasTx(held.transaction().txId()), "and is no longer held");
    // Recorded under the confirming block's slot (31), not the judged slot (32): a rollback to
    // that block itself keeps it drained.
    assertEquals(0, mempool.reAdmitDrainedAbove(31L), "the block at 31 is still on chain");
    assertEquals(1, mempool.reAdmitDrainedAbove(30L), "a rollback below it re-admits");
  }

  // ---- CONS-3: a fetched block's body must match the header's committed block_body_hash --------

  /** The four raw body segments of a minimal (empty) Conway block body. */
  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80}, // transaction_bodies = []
          new byte[] {(byte) 0x80}, // transaction_witness_sets = []
          new byte[] {(byte) 0xA0}, // auxiliary_data_set = {}
          new byte[] {(byte) 0x80}); // invalid_transactions = []

  /** block_body_hash = Blake2b256( || Blake2b256(segment_i) ). */
  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  /**
   * A Conway header [header_body, kes_sig] with the given body-size/body-hash (other fields are
   * plausible filler — only the body hash and the resulting header hash matter here).
   */
  private static byte[] conwayHeader(long slot, long bodySize, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(filled(32, 0x11)) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert
        .writeUInt(bodySize) // 6 block_body_size
        .writeBytes(bodyHash) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // 8 operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version]
        .writeBytes(filled(448, 0x77)) // body_signature
        .toByteArray();
  }

  /** An era-tagged Conway block [7, [header, ...segments]]. */
  private static byte[] conwayBlock(byte[] header, List<byte[]> segments) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] seg : segments) {
      w.writeEncoded(seg);
    }
    return w.toByteArray();
  }

  @Test
  void acceptsABlockWhoseBodyMatchesTheHeaderBodyHash() {
    byte[] header = conwayHeader(42, 4, bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    byte[] expectedHeaderHash = Blake2b.hash256(header);
    // Must not throw: header hash matches and the body hashes to the header's committed body hash.
    NodeFollower.validateFetchedBlock(raw, expectedHeaderHash, Point.at(42, expectedHeaderHash));
  }

  @Test
  void rejectsABlockWhoseBodyDoesNotMatchTheHeaderBodyHash() {
    // The header commits to the EMPTY_BODY hash, but the block carries a *different* body
    // (a non-empty transaction_bodies segment). A malicious peer can keep the announced header
    // and substitute the body; the header-hash check alone would not catch it (CONS-3).
    byte[] header = conwayHeader(42, 4, bodyHashOf(EMPTY_BODY));
    List<byte[]> tamperedBody =
        List.of(
            new byte[] {(byte) 0x81, (byte) 0xA0}, // transaction_bodies = [ {} ] — different!
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0xA0},
            new byte[] {(byte) 0x80});
    byte[] raw = conwayBlock(header, tamperedBody);
    byte[] expectedHeaderHash =
        Blake2b.hash256(header); // header unchanged → its hash still matches
    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () ->
                NodeFollower.validateFetchedBlock(
                    raw, expectedHeaderHash, Point.at(42, expectedHeaderHash)));
    assertTrue(ex.getMessage().toLowerCase().contains("body hash"), ex.getMessage());
  }

  @Test
  void rejectsABlockWhoseHeaderHashIsNotTheRequestedOne() {
    byte[] header = conwayHeader(42, 4, bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    byte[] wrongExpected = filled(32, 0xAB);
    assertThrows(
        ProtocolException.class,
        () -> NodeFollower.validateFetchedBlock(raw, wrongExpected, Point.at(42, wrongExpected)));
  }

  @Test
  void rejectsABlockWhoseDecodedHeaderFieldsDoNotMatchTheChainSyncHeader() {
    byte[] header = conwayHeader(42, 4, bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    BlockHeader expectedHeader =
        new BlockHeader(
            view.header().eraIndex(),
            view.header().blockNo() + 1,
            view.header().slot(),
            view.header().prevHash(),
            view.header().issuerVkeyHash(),
            view.header().vrfOutput(),
            view.header().bodySize(),
            view.header().bodyHash(),
            view.header().opcertCounter(),
            view.header().protocolMajor(),
            view.header().protocolMinor(),
            view.header().rawHeader());

    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () ->
                NodeFollower.validateFetchedBlock(
                    raw, expectedHeader, Point.at(view.header().slot(), view.headerHash())));

    assertTrue(ex.getMessage().toLowerCase().contains("block number"), ex.getMessage());
  }

  @Test
  void acceptsAndDecodesADijkstraRankingBlock() throws Exception {
    // A real magic-164 Leios ranking block (Dijkstra arm 8): bean must accept it on the N2N follow
    // path so a follower crosses the Conway→Dijkstra hard fork. The transaction-bearing body is the
    // first four (Conway) segwit segments; the two Leios segments (announced_eb, certificate) carry
    // no transactions. Regression for the silent HF stall — before this, validateFetchedBlock threw
    // "non-Conway block" and the follower wedged at epoch 4.
    byte[] raw;
    try (var in = getClass().getResourceAsStream("/leios/rb-81117-dijkstra.cbor")) {
      raw = in.readAllBytes();
    }
    BlockView view = BlockView.decode(raw);
    byte[] expectedHeaderHash = view.headerHash();
    // F-series decision (security-b follow-up 1): bean's retired 6-segment form is read by replay
    // and offline tools but refused at the fetch boundary, as upstream's Dijkstra block is exactly
    // [header, block_body] (cardano-ledger 9df9f98c Dijkstra/Block.hs:29,:39).
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () ->
                NodeFollower.validateFetchedBlock(
                    raw,
                    expectedHeaderHash,
                    Point.at(view.header().slot(), expectedHeaderHash)));
    assertTrue(refused.getMessage().contains("[header, block_body]"), refused.getMessage());
    assertTrue(view.isDijkstra(), "still parsed as a Dijkstra ranking block");
    assertEquals(81117L, view.header().blockNo());
    assertTrue(ConwayShapedBody.of(view) != null, "replay still reads the legacy 6-segment body");
  }

  // ---- T1.1: decode-once seam — adoptDecodedBlock drives adoption from a pre-decoded block ------

  /** A recording {@link BlockSink} that captures the single applyBlock call. */
  private static final class RecordingSink implements BlockSink {
    LedgerPoint appliedPoint;
    byte[] appliedRaw;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      this.appliedPoint = point;
      this.appliedRaw = rawBlock;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  /**
   * The refactored adopt path consumes a block decoded <em>once</em> (a {@link
   * NodeFollower.DecodedBlock}) and never re-decodes it: it persists, applies, and times each
   * stage. This is both the decode-once optimisation (T1.1) and the seam the replay benchmark
   * drives with no network. The block links as a genesis successor (null prev_hash → empty array).
   */
  @Test
  void adoptDecodedBlockPersistsAppliesAndTimesEachStage(@TempDir Path dir) {
    byte[] header = conwayHeader(7, 4, bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    NodeFollower.DecodedBlock decoded = new NodeFollower.DecodedBlock(view, body);

    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    RecordingSink sink = new RecordingSink();
    RecordingStageTimer timer = new RecordingStageTimer();

    // No validator (CONS-2 off) and no mempool: only PERSIST + APPLY should fire.
    NodeFollower.adoptDecodedBlock(chainDb, sink, null, null, header, decoded, timer);

    assertArrayEquals(
        view.headerHash(), chainDb.tip().orElseThrow().hash(), "the block became the chain tip");
    assertArrayEquals(raw, sink.appliedRaw, "the ledger applied the exact raw block bytes");
    assertEquals(7, sink.appliedPoint.slot());
    assertArrayEquals(view.headerHash(), sink.appliedPoint.hash());
    assertEquals(1, timer.count(StageTimer.Stage.PERSIST), "chain-store add timed once");
    assertEquals(1, timer.count(StageTimer.Stage.APPLY), "ledger apply timed once");
    assertEquals(
        0, timer.count(StageTimer.Stage.WITNESS_VERIFY), "no validator → no witness-verify stage");
    assertEquals(0, timer.count(StageTimer.Stage.MEMPOOL), "no mempool → no mempool stage");
    chainDb.close();
  }

  /** With a mempool present, adoption advances its slot and runs the MEMPOOL stage. */
  @Test
  void adoptDecodedBlockMaintainsTheMempool(@TempDir Path dir) {
    byte[] header = conwayHeader(31, 4, bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    NodeFollower.DecodedBlock decoded =
        new NodeFollower.DecodedBlock(view, ConwayBlockBody.decode(view.bodySegments()));

    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    RecordingStageTimer timer = new RecordingStageTimer();

    NodeFollower.adoptDecodedBlock(
        chainDb, new RecordingSink(), mempool, null, header, decoded, timer);

    // The tip moved to the adopted block (31); the mempool judges at its successor (tip+1, OWNER
    // 2026-11-02, as cardano-node's tickLedgerState).
    assertEquals(32, mempool.currentSlot(), "mempool slot advanced to the adopted block's slot");
    assertEquals(1, timer.count(StageTimer.Stage.MEMPOOL), "mempool maintenance timed once");
    chainDb.close();
  }
}
