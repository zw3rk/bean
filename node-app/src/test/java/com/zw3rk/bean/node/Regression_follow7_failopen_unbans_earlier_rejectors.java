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
 * FOLLOW-7 — the #77 fail-open must reverse the sub-quorum bans it laid down before the quorum
 * tripped.
 *
 * <p>{@code failOpenOrBan} bans each distinct rejector of a header while {@code distinct < quorum};
 * only when the quorum is finally reached does the header flip to FAIL_OPEN (a likely bean bug, not
 * adversaries). The earlier rejectors were therefore banned <em>by mistake</em> — but with no unban
 * API the {@code banned} set only ever grew, so each false-rejected canonical header permanently
 * cost up to {@code quorum-1} honest peers. Over a σ/η bug spanning many headers that slowly
 * strangles the follow — the exact durability hole #77 set out to close.
 *
 * <p>The fix lifts every earlier ban on the hash the moment it flips to FAIL_OPEN. This test drives
 * the real {@link MultiPeerFollower#runPeer} path: two peers reject a canonical header first (each
 * a sub-quorum ban), then a third rejects the SAME header and trips the default quorum of 3 — and
 * the two earlier rejectors must be un-banned (followable again). In-package to reach {@code
 * runPeer}/{@code registry()} and the crypto-stubbed {@link PeerHeaderValidator}, mirroring {@link
 * Regression_77_follow_fail_open_no_ban_all_wedge}.
 */
final class Regression_follow7_failopen_unbans_earlier_rejectors {

  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);

  @Test
  @Timeout(15)
  void quorumFlipUnbansTheEarlierSubQuorumRejectors(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // our tip is block 3 at slot 300
    byte[] tip = db.tip().orElseThrow().hash();
    // A canonical successor that LINKS cleanly to our tip — the reject is a VALIDATION false-reject
    // (the σ/nonce bug class the fail-open exists for), not a link failure.
    byte[] h4 = hdr(4, 400, tip, 0x40);

    // Three distinct discovered peers, NO seed configured, so the seedless quorum path governs (the
    // default quorum is 3). cryptoAccept=false ⇒ the validator false-rejects the canonical header.
    Map<String, ScriptedPeer> peers = new HashMap<>();
    peers.put("p1", rejectingPeer(tip, h4));
    peers.put("p2", rejectingPeer(tip, h4));
    peers.put("p3", rejectingPeer(tip, h4));
    MultiPeerFollower follower = follower(db, peers, Set.of());

    // p1 rejects first — a lone sub-quorum reject ⇒ BANNED.
    follower.runPeer("p1", () -> !peers.get("p1").exhausted());
    assertTrue(follower.registry().isBanned("p1"), "the first sub-quorum rejector is banned");

    // p2 rejects the same header — distinct=2, still sub-quorum ⇒ BANNED.
    follower.runPeer("p2", () -> !peers.get("p2").exhausted());
    assertTrue(follower.registry().isBanned("p2"), "the second sub-quorum rejector is banned");

    // p3 rejects the same header — distinct=3 reaches the quorum ⇒ the hash flips to FAIL_OPEN. The
    // crux: the two earlier bans (p1, p2) must now be LIFTED — they were honest peers wrongly
    // banned.
    follower.runPeer("p3", () -> !peers.get("p3").exhausted());

    assertFalse(
        follower.registry().isBanned("p1"),
        "the flip to FAIL_OPEN un-bans the first earlier rejector (followable again)");
    assertFalse(
        follower.registry().isBanned("p2"),
        "the flip to FAIL_OPEN un-bans the second earlier rejector (followable again)");
    assertFalse(
        follower.registry().isBanned("p3"), "the quorum-tripping peer itself is never banned");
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
