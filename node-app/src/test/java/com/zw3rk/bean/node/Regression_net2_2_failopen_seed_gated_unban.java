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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * NET2-2 — the fail-open retroactive unban must be seed-gated.
 *
 * <p>Before the fix, any 3 distinct peers rejecting the same header hash flipped the hash to
 * FAIL_OPEN and lifted every earlier sub-quorum ban — even with seeds configured and none among the
 * rejectors — so 3 sybils could unban one another in a revolving door. The fix lifts earlier bans
 * only when a configured seed is among the rejectors ({@code decision.seedRejected()}) or no seeds
 * are configured at all; the current peer still fails open (no new ban, hold + retry).
 *
 * <p>Negative (adversarial): seeds configured, 3 non-seed sybils reject the same header — the first
 * two stay banned after the quorum trips (fails pre-fix, which unbans them). Positive (control):
 * when the seed itself rejects the header, the earlier bans are still lifted (passes pre- and
 * post-fix), and the quorum-tripping peer is never banned in either case.
 */
final class Regression_net2_2_failopen_seed_gated_unban {

  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);

  @Test
  @Timeout(15)
  void nonSeedQuorumWithSeedsConfiguredKeepsEarlierBans(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // our tip is block 3 at slot 300
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);

    Map<String, ScriptedPeer> peers = new HashMap<>();
    peers.put("sybil1", rejectingPeer(tip, h4));
    peers.put("sybil2", rejectingPeer(tip, h4));
    peers.put("sybil3", rejectingPeer(tip, h4));
    // Seeds are configured but none serves this header — pure non-seed agreement.
    MultiPeerFollower follower = follower(db, peers, Set.of("seedA", "seedB"));

    follower.runPeer("sybil1", () -> !peers.get("sybil1").exhausted());
    assertTrue(follower.registry().isBanned("sybil1"), "lone sub-quorum rejector is banned");

    follower.runPeer("sybil2", () -> !peers.get("sybil2").exhausted());
    assertTrue(follower.registry().isBanned("sybil2"), "second sub-quorum rejector is banned");

    // The third sybil trips the quorum: the hash fails open, so sybil3 itself is NOT banned —
    // but the two earlier bans must STAND (no seed vouched for this header).
    follower.runPeer("sybil3", () -> !peers.get("sybil3").exhausted());

    assertFalse(
        follower.registry().isBanned("sybil3"), "the quorum-tripping peer still fails open");
    assertTrue(
        follower.registry().isBanned("sybil1"),
        "a non-seed quorum must not lift the first ban when seeds are configured");
    assertTrue(
        follower.registry().isBanned("sybil2"),
        "a non-seed quorum must not lift the second ban when seeds are configured");
  }

  @Test
  @Timeout(15)
  void seedRejectorStillLiftsEarlierBans(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);

    Map<String, ScriptedPeer> peers = new HashMap<>();
    peers.put("p1", rejectingPeer(tip, h4));
    peers.put("seedA", rejectingPeer(tip, h4));
    MultiPeerFollower follower = follower(db, peers, Set.of("seedA"));

    follower.runPeer("p1", () -> !peers.get("p1").exhausted());
    assertTrue(follower.registry().isBanned("p1"), "lone sub-quorum rejector is banned");

    // The configured seed rejects the SAME header — a likely bean bug, so the hash fails open
    // even sub-quorum, and the earlier mistaken ban is lifted (seed-backed recovery preserved).
    follower.runPeer("seedA", () -> !peers.get("seedA").exhausted());

    assertFalse(
        follower.registry().isBanned("p1"),
        "a seed rejector still lifts the earlier ban (seed-backed recovery)");
    assertFalse(follower.registry().isBanned("seedA"), "the seed itself is never banned");
  }

  // ================================ scaffolding ================================

  private static MultiPeerFollower follower(
      ChainDb db, Map<String, ScriptedPeer> peers, Set<String> seeds) {
    MultiPeerFollower f =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(/* cryptoAccept= */ false),
            16,
            peers::get, // address → its scripted peer session
            Point.ORIGIN,
            0L,
            MultiPeerConfig.builder().seedPeers(seeds).build());
    return f;
  }

  /** A scripted peer that positions its cursor at our tip and then rolls forward {@code h4}. */
  private static ScriptedPeer rejectingPeer(byte[] tip, byte[] h4) {
    return new ScriptedPeer(
        Point.at(300, tip),
        List.of(
            new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP), // cursor positioning
            new ChainSyncMessage.RollForward(h4, ANY_TIP)));
  }

  /** A scripted peer: a fixed findIntersect reply and a queue of requestNext messages. */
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
      return new ArrayList<>();
    }

    @Override
    public void close() {}

    boolean exhausted() {
      return script.isEmpty();
    }
  }
}
