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

import static com.zw3rk.bean.node.FollowRegressionSupport.conwayBlock;
import static com.zw3rk.bean.node.FollowRegressionSupport.hashOf;
import static com.zw3rk.bean.node.FollowRegressionSupport.hdr;
import static com.zw3rk.bean.node.FollowRegressionSupport.ourChain;
import static com.zw3rk.bean.node.FollowRegressionSupport.validatorFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for FOLLOW-2 (2026-07-13 deep review §A) — a <b>disconnected peer's stale candidate
 * fragment must not win the cross-peer fold and abort the whole selection pass</b>.
 *
 * <p><b>The bug.</b> {@code runPeer}'s per-connection {@code finally} removed only {@code sessions}
 * and {@code nonceByPeer}, never the peer's registry fragment. So after a peer disconnected, {@code
 * selection.bestPeer} — which folds over {@code registry.candidateTips()} — kept seeing that peer's
 * stale (possibly higher) tip. While the stale fragment won, {@code selectAndMaybeSwitch} hit
 * {@code fragment == null || session == null → return} and abandoned the ENTIRE pass every tick,
 * never trying the next-best CONNECTED peer — so bean adopted nothing even though a live peer
 * offered a chain ahead of us. (The same stale tip also fed {@code bestCandidateBlockNoCache},
 * suppressing forging.)
 *
 * <p><b>The fix.</b> Drop the peer's registry fragment in the per-connection {@code finally} (a
 * reconnect rebuilds it via {@code openFragment}). A gone peer's fragment can then neither win nor
 * abort the fold, and selection falls through to the best CONNECTED peer.
 *
 * <p>This drives the real {@code runPeer} path for both peers: peerA (whose bodies never fetch, so
 * it builds a fragment AHEAD of us but never adopts) then disconnects; peerB stays connected with a
 * real, adoptable block one ahead of us. With the bug, peerA's lingering block-5 fragment
 * out-scores peerB and — being session-less — aborts every pass, so the tip stays frozen at block
 * 3; with the fix, peerA's fragment is dropped on disconnect and bean adopts peerB's block 4.
 */
final class Regression_follow2_disconnected_peer_fragment_dropped {

  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);

  /**
   * A scripted peer. When {@code failFetch} it serves NO bodies (a short fetch), so its validated
   * headers extend the candidate fragment AHEAD of our tip but the reorg never adopts — the exact
   * "ahead-but-not-adopted, then disconnects" state whose stale fragment used to linger.
   */
  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();
    private final List<byte[]> streamed = new ArrayList<>();
    private final boolean failFetch;

    ScriptedPeer(Point intersect, List<ChainSyncMessage> messages, boolean failFetch) {
      this.intersect = intersect;
      this.failFetch = failFetch;
      this.script.addAll(messages);
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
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
      if (failFetch) {
        return List.of(); // short fetch ⇒ CANNOT_FETCH ⇒ headers extend, chain does not adopt
      }
      List<byte[]> out = new ArrayList<>();
      for (byte[] ns8 : streamed) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
          out.add(conwayBlock(h.rawHeader()));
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

  @Test
  @Timeout(15)
  void disconnectedPeerFragmentNeitherWinsNorAbortsSelection(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash(); // block 3, slot 300

    // peerA: a chain two ahead (block 4a, 5a) whose bodies never fetch — it builds a fragment to
    // block 5 but never adopts, then disconnects (script exhausts). Its stale block-5 fragment is
    // what used to linger and win the fold.
    byte[] h4a = hdr(4, 400, tip, 0x4A);
    byte[] h5a = hdr(5, 500, hashOf(h4a), 0x4A);
    ScriptedPeer peerA =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4a, ANY_TIP),
                new ChainSyncMessage.RollForward(h5a, ANY_TIP),
                new ChainSyncMessage.AwaitReply()),
            /* failFetch= */ true);

    // peerB: a real, adoptable block one ahead of us (block 4b) — the next-best CONNECTED peer that
    // selection must fall through to once peerA is gone.
    byte[] h4b = hdr(4, 410, tip, 0x4B);
    ScriptedPeer peerB =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(h4b, ANY_TIP),
                new ChainSyncMessage.AwaitReply()),
            /* failFetch= */ false);

    Map<String, MultiPeerFollower.PeerSession> peers = new HashMap<>();
    peers.put("peerA", peerA);
    peers.put("peerB", peerB);
    MultiPeerFollower f =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(true),
            8,
            peers::get,
            Point.ORIGIN,
            0L);

    // 1) peerA runs to completion: fragment reaches block 5 but never adopts (fetch fails), then it
    // disconnects. Our tip stays at block 3.
    f.runPeer("peerA", () -> !peerA.exhausted());
    assertEquals(
        3, db.tip().orElseThrow().blockNo(), "peerA never adopts — its bodies never fetch");

    // THE FIX: peerA's fragment is dropped from the registry on disconnect, so it can no longer win
    // the fold. (Before the fix it lingered at block 5 — the higher, session-less winner.)
    assertFalse(
        f.registry().candidateTips().containsKey("peerA"),
        "a disconnected peer's stale fragment must be dropped from the registry (FOLLOW-2)");

    // 2) peerB runs: its flush triggers the cross-peer selection. With peerA gone, peerB's block 4
    // is the best candidate and is adopted; with the bug, peerA's lingering block-5 fragment wins
    // but has no session, so the pass aborts and nothing is adopted (tip frozen at 3).
    f.runPeer("peerB", () -> !peerB.exhausted());
    assertEquals(
        4,
        db.tip().orElseThrow().blockNo(),
        "selection falls through to the best CONNECTED peer instead of aborting on a ghost"
            + " (FOLLOW-2)");
  }
}
