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

import static com.zw3rk.bean.node.FollowRegressionSupport.hdr;
import static com.zw3rk.bean.node.FollowRegressionSupport.ourChain;
import static com.zw3rk.bean.node.FollowRegressionSupport.validatorFactory;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * M3: a hash-only anchor (a fallback-start hash in no store, so no block number or slot is known)
 * admitted any first block number, and {@code preferCandidate} then preferred the inflated number.
 * Upstream always checks the first header against an annotated tip, {@code actualBlockNo ==
 * expectedBlockNo} (ouroboros-consensus {@code HeaderValidation.hs:365-426, :309-321}); no
 * hash-only anchor exists. The follower now refuses the fragment (the peer is not blamed) and
 * counts it; a positioned anchor still enforces exact block-number succession.
 */
final class Regression_m3_hash_only_anchor_is_refused {

  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);

  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();

    ScriptedPeer(Point intersect, List<ChainSyncMessage> messages) {
      this.intersect = intersect;
      this.script.addAll(messages);
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(intersect, ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      return script.isEmpty() ? new ChainSyncMessage.Done() : script.removeFirst();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return List.of();
    }

    @Override
    public void close() {}

    boolean exhausted() {
      return script.isEmpty();
    }
  }

  private static MultiPeerFollower follower(
      ChainDb db, Map<String, MultiPeerFollower.PeerSession> peers, Point fallbackStart) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(true),
        8,
        peers::get,
        fallbackStart,
        0L);
  }

  /**
   * Runs {@code peerName} to completion, sampling the registry on every loop so a fragment that
   * lives only while the peer is connected is seen. Returns the highest candidate tip block number
   * seen for it, or -1 when it never had a fragment.
   */
  private static long runAndSample(MultiPeerFollower f, String peerName, ScriptedPeer peer) {
    long[] best = {-1};
    f.runPeer(
        peerName,
        () -> {
          var view = f.registry().candidateTips().get(peerName);
          if (view != null) {
            best[0] = Math.max(best[0], view.blockNo());
          }
          return !peer.exhausted();
        });
    return best[0];
  }

  /** (-) The fallback-start hash is in no store: the anchor is hash-only and is refused. */
  @Test
  @Timeout(15)
  void aHashOnlyAnchorIsRefusedAndCounted(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] unknown = new byte[32];
    Arrays.fill(unknown, (byte) 0x77);
    Point seed = Point.at(50, unknown);
    // An inflated first block number: block 999 off a seed that is not block 998.
    byte[] inflated = hdr(999, 400, unknown, 0x4A);
    ScriptedPeer peer =
        new ScriptedPeer(
            seed,
            List.of(
                new ChainSyncMessage.RollBackward(seed, ANY_TIP),
                new ChainSyncMessage.RollForward(inflated, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));
    Map<String, MultiPeerFollower.PeerSession> peers = new HashMap<>();
    peers.put("peerA", peer);
    MultiPeerFollower f = follower(db, peers, seed);
    long before = MultiPeerFollower.hashOnlyAnchorRefusals();

    long seen = runAndSample(f, "peerA", peer);

    assertTrue(MultiPeerFollower.hashOnlyAnchorRefusals() > before, "the refusal is counted");
    assertEquals(-1, seen, "no fragment is built off a hash-only anchor: block 999 never competes");
    assertEquals(3, db.tip().orElseThrow().blockNo(), "our chain is untouched");
  }

  /** (+) A positioned anchor (our stored tip) still follows, and counts nothing. */
  @Test
  @Timeout(15)
  void aPositionedAnchorStillFollows(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash(); // block 3, slot 300
    byte[] next = hdr(4, 410, tip, 0x4B);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(next, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));
    Map<String, MultiPeerFollower.PeerSession> peers = new HashMap<>();
    peers.put("peerA", peer);
    MultiPeerFollower f = follower(db, peers, Point.ORIGIN);
    long before = MultiPeerFollower.hashOnlyAnchorRefusals();

    runAndSample(f, "peerA", peer);

    assertEquals(before, MultiPeerFollower.hashOnlyAnchorRefusals(), "nothing refused");
  }

  /** (-) A positioned anchor refuses a first header whose block number is not anchor + 1. */
  @Test
  @Timeout(15)
  void aPositionedAnchorRefusesAnInflatedFirstBlockNumber(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] inflated = hdr(999, 410, tip, 0x4B);
    ScriptedPeer peer =
        new ScriptedPeer(
            Point.at(300, tip),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                new ChainSyncMessage.RollForward(inflated, ANY_TIP),
                new ChainSyncMessage.AwaitReply()));
    Map<String, MultiPeerFollower.PeerSession> peers = new HashMap<>();
    peers.put("peerA", peer);
    MultiPeerFollower f = follower(db, peers, Point.ORIGIN);

    long best = runAndSample(f, "peerA", peer);

    assertTrue(best < 999, "block 999 off block 3 is not an extension: " + best);
  }
}
