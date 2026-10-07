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
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #110 (the remaining two multi-peer-follow bugs, proven live on magic-164
 * 2026-07-04). The magic-164 (Leios) net is <b>Dijkstra</b> (pv-12), but the multi-peer follow path
 * ({@code --peers}) was Conway-only at four gates: {@code MultiPeerFollower#handle} skipped a
 * non-Conway {@code RollForward} ({@code !header.isConway()}), {@code PeerHeaderValidator#verify} /
 * {@code #fastForwardThrough} rejected/skipped non-Conway headers, {@code SelectView#from} threw
 * via {@code requireConway()} on a Dijkstra candidate tip, and the reorg-commit re-wrapped the
 * stored header with a hardcoded Conway era tag. So on the Dijkstra net the follow adopted
 * <b>nothing</b>:
 *
 * <ol>
 *   <li><b>Stale intersect / no forward progress</b> — the committed tip froze at the boot tip, so
 *       {@code recentCheckpoints} (and therefore the {@code findIntersect} offer) stayed pinned
 *       there while the network moved on (the ~33 h gap); peers still opened fragments at the stale
 *       tip and the follow never advanced.
 *   <li><b>DB regression</b> — nothing was adopted, so nothing settled into the {@link
 *       ImmutableDb}; every multi-peer run left the settled store at the boot tip and a restart
 *       resumed low (forced from-genesis re-sync).
 * </ol>
 *
 * <p>The fix makes the follow/fork-choice path parse Conway AND Dijkstra ({@code isParsed()}), so a
 * same-chain Dijkstra peer intersects at the real recent tip and the follow advances and settles —
 * the single-peer {@code NodeFollower} already used {@code isParsed()} at the analogous gate, which
 * is why only {@code --peers} regressed. The #110 deep-rollback guard, the #171 self-abandon and
 * the snapshot (preview/preprod, Conway) paths are all preserved.
 */
final class Regression_110_multipeer_dijkstra_follow {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);
  private static final byte[] SEG_ARR = {(byte) 0x80};
  private static final byte[] SEG_MAP = {(byte) 0xa0};
  private static final int K =
      8; // injected small so settling past k is exercised without a k-chain

  // ---- Dijkstra block/header harness (arm 8, telescope 7; 6 body segments) ----------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** The block_body_hash the strict FetchedBlockVerifier recomputes for {@link #dijkstraBlock}. */
  private static byte[] emptyDijkstraBodyHash() {
    byte[][] segs = {SEG_ARR, SEG_ARR, SEG_MAP, SEG_ARR, SEG_ARR, SEG_ARR};
    byte[] concat = new byte[segs.length * 32];
    for (int i = 0; i < segs.length; i++) {
      System.arraycopy(Blake2b.hash256(segs[i]), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(prevHash.length == 0 ? new byte[] {(byte) 0xf6} : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x40))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(emptyDijkstraBodyHash())
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(12) // protocol major 12 — Dijkstra
        .writeUInt(0)
        .writeBytes(filled(448, 0x77)) // body_signature (KES sig)
        .toByteArray();
  }

  /** A Dijkstra ns8 header: {@code [7, #6.24(bare_praos_header)]}. */
  private static byte[] dijkstraHeader(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.DIJKSTRA_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash))
        .toByteArray();
  }

  private static byte[] hashOf(byte[] ns8) {
    return BlockHeader.decode(ns8).headerHash();
  }

  /**
   * A Dijkstra ranking block: arm 8, [header, tx_bodies, tx_wits, aux, invalid, announced_eb,
   * cert].
   */
  private static byte[] dijkstraBlock(byte[] bareHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.DIJKSTRA_BLOCK)
        .writeArrayHeader(7)
        .writeEncoded(bareHeader)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, dijkstraBlock(h.rawHeader()));
  }

  /** A scripted peer: a fixed findIntersect reply, a queue of ChainSync messages, real bodies. */
  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();
    private final List<byte[]> streamed = new ArrayList<>();
    final List<List<Point>> intersectOffers = new ArrayList<>();

    ScriptedPeer(Point intersect, List<ChainSyncMessage> messages) {
      this.intersect = intersect;
      this.script.addAll(messages);
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      intersectOffers.add(List.copyOf(points));
      return new ChainSyncMessage.IntersectFound(intersect, ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      ChainSyncMessage msg = script.isEmpty() ? new ChainSyncMessage.Done() : script.removeFirst();
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      List<byte[]> out = new ArrayList<>();
      for (byte[] ns8 : streamed) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
          out.add(dijkstraBlock(h.rawHeader()));
        }
      }
      return out;
    }

    @Override
    public void close() {}

    boolean exhausted() {
      return script.isEmpty();
    }
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static Supplier<PeerHeaderValidator> validatorFactory() {
    PraosNonces seed =
        new PraosNonces(
            new Nonce(filled(32, 0x01)),
            new Nonce(filled(32, 0x02)),
            new Nonce(filled(32, 0x03)),
            new Nonce(filled(32, 0x04)),
            new Nonce(filled(32, 0x05)));
    return () ->
        new PeerHeaderValidator(
            seed,
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> true, // stub the crypto chain; the era-gate is under test
            2160);
  }

  private static MultiPeerFollower follower(
      ChainDb db, MultiPeerFollower.PeerSession peer, Point fallbackStart) {
    MultiPeerFollower f =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            address -> peer,
            fallbackStart,
            0L,
            MultiPeerConfig.builder().securityParamK(K).build());
    return f;
  }

  /** Seed a fresh ChainDb with the Dijkstra chain h0..hTip; return the (db, tip) pair. */
  private static ChainDb seedChain(java.nio.file.Path immutableDir, int tip) {
    ChainDb db = new ChainDb(new ImmutableDb(immutableDir), K);
    byte[] prev = new byte[0];
    for (int n = 0; n <= tip; n++) {
      byte[] h = dijkstraHeader(n, 100L * n, prev);
      db.addBlock(toBlock(h));
      prev = hashOf(h);
    }
    return db;
  }

  /** A findIntersect reply + a script that rolls forward from {@code tip} to {@code tip+count}. */
  private static ScriptedPeer aheadPeer(
      ChainDb db, byte[] tipHash, long tipSlot, int fromNo, int count) {
    List<ChainSyncMessage> script = new ArrayList<>();
    script.add(new ChainSyncMessage.RollBackward(Point.at(tipSlot, tipHash), ANY_TIP));
    byte[] prev = tipHash;
    for (int n = fromNo; n < fromNo + count; n++) {
      byte[] h = dijkstraHeader(n, 100L * n, prev);
      script.add(new ChainSyncMessage.RollForward(h, ANY_TIP));
      prev = hashOf(h);
    }
    script.add(new ChainSyncMessage.AwaitReply()); // peer at its tip → flush the buffered run
    return new ScriptedPeer(Point.at(tipSlot, tipHash), script);
  }

  /**
   * Problem 1 (stale intersect / no forward progress): a from-genesis producer at tip N following a
   * same-chain <b>Dijkstra</b> peer must intersect NEAR N (its own recent tip, not near genesis)
   * and the committed tip must ADVANCE past N+k. Before the fix, {@code handle} skipped every
   * Dijkstra RollForward, so the tip froze at N and the intersect stayed pinned there forever.
   */
  @Test
  @Timeout(30)
  void dijkstraSameChainPeerIntersectsNearTipAndTheFollowAdvances(@TempDir java.nio.file.Path dir) {
    ChainDb db = seedChain(dir.resolve("immutable"), 3); // tip N = block 3 @ slot 300
    byte[] tipN = db.tip().orElseThrow().hash();
    long tipNslot = db.tip().orElseThrow().slotNo();
    // The peer has our chain and is 37 blocks ahead (past k=8): blocks 4..40.
    ScriptedPeer peer = aheadPeer(db, tipN, tipNslot, 4, 37);

    // Production from-genesis: fallbackStart is the boot tip (a real stored block), never origin.
    MultiPeerFollower f = follower(db, peer, Point.at(tipNslot, tipN));
    f.runPeer("hub", () -> !peer.exhausted());

    assertFalse(f.registry().isBanned("hub"), "a same-chain Dijkstra peer must NOT be banned");
    // The intersect LEADS with our real recent tip (slot 300), not a stale near-genesis point.
    List<Point> offered = peer.intersectOffers.get(0);
    assertEquals(
        tipNslot, offered.get(0).slotNo(), "the intersect leads with the node's real recent tip");
    // The follow ADVANCED forward well past N+k — the tip is no longer frozen at N.
    assertEquals(
        40,
        db.tip().orElseThrow().blockNo(),
        "the follow adopted the Dijkstra chain forward to 40");
    assertTrue(
        db.tip().orElseThrow().blockNo() >= 3 + K,
        "the committed tip advanced past N+k (not frozen)");
    db.close();
  }

  /**
   * Problem 2 (DB regression / forced genesis re-sync): after a multi-peer <b>Dijkstra</b> follow
   * advances the tip past k, the run beyond k must SETTLE into the {@link ImmutableDb}, so a fresh
   * follower (a restart) resumes at the real settled tip — never re-syncing from genesis. Before
   * the fix, nothing was adopted so nothing settled and the restart resumed at the boot tip.
   */
  @Test
  @Timeout(30)
  void dijkstraMultiPeerSettlesSoARestartResumesAtTheRealTip(@TempDir java.nio.file.Path dir) {
    ChainDb db = seedChain(dir.resolve("immutable"), 3);
    byte[] tipN = db.tip().orElseThrow().hash();
    long tipNslot = db.tip().orElseThrow().slotNo();
    ScriptedPeer peer = aheadPeer(db, tipN, tipNslot, 4, 37); // → tip 40

    MultiPeerFollower f = follower(db, peer, Point.at(tipNslot, tipN));
    f.runPeer("hub", () -> !peer.exhausted());

    assertEquals(40, db.tip().orElseThrow().blockNo(), "the multi-peer follow reached tip 40");
    db.awaitSettled();
    // Everything past k settles: tip 40, k=8 ⇒ settled tip = block 32.
    assertEquals(
        32L,
        db.settledTip().orElseThrow().blockNo(),
        "the advancing tip settled into the ImmutableDb (tip 40 - k 8)");
    db.close();

    // A restart (fresh ChainDb over the same immutable dir, empty volatile) resumes at the settled
    // tip — NOT at genesis / the boot tip. This is what stops the forced from-genesis re-sync.
    ChainDb resumed = new ChainDb(new ImmutableDb(dir.resolve("immutable")), K);
    assertEquals(
        32L,
        resumed.tip().orElseThrow().blockNo(),
        "a fresh follower resumes at the real settled tip (32), never re-syncing from genesis");
    resumed.close();
  }
}
