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
import static com.zw3rk.bean.node.FollowRegressionSupport.toBlock;
import static com.zw3rk.bean.node.FollowRegressionSupport.validatorFactory;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A-HIGH-04 (2026-08-17 pre-publication catalogue) — the #171/#175 equal-height self-abandon was
 * REVERTED at the commit stage, so bean never actually left its private equal-height fork.
 *
 * <p><b>The bug.</b> {@code MultiPeerSelection.bestPeer} reaches the abandon clause only when the
 * STRICT Praos order does <em>not</em> prefer the candidate ({@code preferCandidate(ourTip,
 * cand) == false} — our own forge wins the VRF tiebreak, which is exactly why keeping it strands the
 * producer). The FOLLOW-5 commit guard then re-evaluated that same strict predicate — false by
 * construction on this path — so {@code ChainDbReorgExecutor} returned {@code KEPT} after fetching
 * the bodies and the switch was silently undone every tick. Net effect on the deployed
 * {@code --abandon-equal-height-fork} producer: the feature was inert and bean kept re-forging on its
 * un-diffusable fork (the #114 100%-orphan strand the flag exists to escape).
 *
 * <p><b>The fix.</b> The commit guard re-checks the SAME policy that selected the candidate ({@code
 * selection.bestPeer} against the LIVE tip), not the raw strict order. So the abandon's precondition
 * (equal height, different block, within the ChainOrder VRF window) is re-validated against the tip
 * as it stands at commit — while the forge race FOLLOW-5 exists to catch is preserved intact: a forge
 * that lands a strictly-HIGHER block during the body fetch still vetoes the switch, on both the
 * strict and the abandon path.
 *
 * <p>The pre-existing regressions ({@code Regression_171b_multipeer_producer_equal_height_abandon},
 * {@code Regression_leios_abandon_own_fork_at_equal_height}) assert only {@code bestPeer(...)}'s
 * return value — the selection stage — which is why the commit-stage veto survived. This one drives
 * the real follower ({@code selectAndMaybeSwitch} → the real {@link ChainDbReorgExecutor} + {@link
 * ReorgCoordinator}) over a real {@link ChainDb} and asserts on the COMMITTED tip.
 */
final class Regression_171c_equal_height_abandon_reverted_at_commit {

  /** Bean's own forge: block 4 at slot 400, VRF tag 0x40 (the numerically SMALLER VRF ⇒ wins). */
  private static final long OUR_FORGE_SLOT = 400;

  /** The network's competing block 4 at slot 402 — 2 slots away, inside the Conway 5-slot window. */
  private static final long NET_SLOT = 402;

  /** A peer session that serves one block body, optionally forging on our tip mid-fetch. */
  private static final class FetchPeer extends SplitPeerSessionAdapter {
    private final ChainDb db;
    private final byte[] candidateBare;
    private final byte[] forgeDuringFetchNs8; // null ⇒ no forge race
    private final AtomicBoolean forged = new AtomicBoolean();

    FetchPeer(ChainDb db, byte[] candidateNs8, byte[] forgeDuringFetchNs8) {
      this.db = db;
      this.candidateBare = BlockHeader.decode(candidateNs8).rawHeader();
      this.forgeDuringFetchNs8 = forgeDuringFetchNs8;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.Done();
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      return new ChainSyncMessage.Done();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      // ForgeLoop.addBlock runs off selectionMonitor, so a forge can land on our tip DURING the
      // reorg body fetch — the race FOLLOW-5's commit guard exists to catch.
      if (forgeDuringFetchNs8 != null && forged.compareAndSet(false, true)) {
        db.addBlock(toBlock(forgeDuringFetchNs8));
      }
      return List.of(conwayBlock(candidateBare));
    }

    @Override
    public void close() {}
  }

  private static MultiPeerFollower follower(ChainDb db, FetchPeer session, boolean abandon) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
        new MultiPeerSelection(ChainOrder.conway(), abandon),
        validatorFactory(true),
        8,
        addr -> session,
        Point.ORIGIN,
        0L);
  }

  /** Register the candidate fragment (anchored at the common ancestor) + session, as follow does. */
  private static void wire(
      MultiPeerFollower f, byte[] ancestorHash, byte[] candidateNs8, FetchPeer session) {
    CandidateFragment frag = new CandidateFragment(ancestorHash, header -> true, 2160);
    frag.extend(BlockHeader.decode(candidateNs8));
    f.registry().register("P", frag);
    f.putSessionForTest("P", session);
  }

  // ---------------------------------------------------------------- the defect (RED before the fix)

  @Test
  @Timeout(15)
  void theAbandonedEqualHeightSwitchIsActuallyCOMMITTED(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // common ancestor: blocks 0..3 (tip block 3 at slot 300)
    byte[] ancestor = db.tip().orElseThrow().hash();

    // Bean forged block 4 privately (VRF 0x40 — it WINS the strict equal-height tiebreak against the
    // network's 0x4A, which is precisely why strict Praos keeps a guaranteed orphan).
    byte[] ourForge4 = hdr(4, OUR_FORGE_SLOT, ancestor, 0x40);
    db.addBlock(toBlock(ourForge4));
    assertEquals(4, db.tip().orElseThrow().blockNo(), "precondition: bean tip is its own block 4");

    // The network's competing block 4, 2 slots away (inside the Conway RestrictedVRFTiebreaker
    // window of 5) ⇒ bestPeer's #171/#175 abandon clause fires and elects this peer.
    byte[] net4 = hdr(4, NET_SLOT, ancestor, 0x4A);
    FetchPeer session = new FetchPeer(db, net4, null);
    MultiPeerFollower f = follower(db, session, /* abandon= */ true);
    wire(f, ancestor, net4, session);

    f.selectAndMaybeSwitch();

    // THE FIX: the commit guard re-checked the abandon policy (not the strict order, which is false
    // by construction here) and let the switch commit — bean left its private equal-height fork.
    // Before the fix the guard returned false and executeReport reported KEPT: the tip stayed on
    // bean's own block 4 and the deployed --abandon-equal-height-fork flag was inert.
    assertArrayEquals(
        hashOf(net4),
        db.tip().orElseThrow().hash(),
        "the equal-height abandon must COMMIT — bean rejoins the network's branch (#171/#175)");
    assertFalse(
        java.util.Arrays.equals(hashOf(ourForge4), db.tip().orElseThrow().hash()),
        "bean must not still be on its own un-diffusable equal-height forge");
  }

  // ------------------------------------------------- FOLLOW-5 preserved on the abandon path (GREEN)

  @Test
  @Timeout(15)
  void aForgeThatLandsAStrictlyHigherBlockDuringTheFetchStillVetoesTheAbandon(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] ancestor = db.tip().orElseThrow().hash();
    byte[] ourForge4 = hdr(4, OUR_FORGE_SLOT, ancestor, 0x40);
    db.addBlock(toBlock(ourForge4));

    // Our block 5 lands on our own block 4 during the body fetch — the tip the switch was decided
    // against is gone, and the candidate (block 4) is now strictly shorter. Neither the strict order
    // nor the abandon clause (which needs EXACTLY equal height) prefers it ⇒ the switch must abort.
    byte[] ourForge5 = hdr(5, OUR_FORGE_SLOT + 20, hashOf(ourForge4), 0x40);
    byte[] net4 = hdr(4, NET_SLOT, ancestor, 0x4A);
    FetchPeer session = new FetchPeer(db, net4, ourForge5);
    MultiPeerFollower f = follower(db, session, /* abandon= */ true);
    wire(f, ancestor, net4, session);

    f.selectAndMaybeSwitch();

    assertEquals(
        5,
        db.tip().orElseThrow().blockNo(),
        "a strictly-higher forge landing mid-fetch keeps the tip — FOLLOW-5 still guards the"
            + " abandon path");
    assertArrayEquals(
        hashOf(ourForge5), db.tip().orElseThrow().hash(), "the fresh forge is not rolled off");
  }

  // ------------------------------------------------------ the strict path is byte-identical (GREEN)

  @Test
  @Timeout(15)
  void withoutTheAbandonPolicyAnEqualHeightCandidateIsStillRefused(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] ancestor = db.tip().orElseThrow().hash();
    byte[] ourForge4 = hdr(4, OUR_FORGE_SLOT, ancestor, 0x40);
    db.addBlock(toBlock(ourForge4));

    // A pure follower / relayed producer (abandon OFF) keeps the strict VRF tiebreak it legitimately
    // wins — the commit guard must not have widened this path.
    byte[] net4 = hdr(4, NET_SLOT, ancestor, 0x4A);
    FetchPeer session = new FetchPeer(db, net4, null);
    MultiPeerFollower f = follower(db, session, /* abandon= */ false);
    wire(f, ancestor, net4, session);

    f.selectAndMaybeSwitch();

    assertArrayEquals(
        hashOf(ourForge4),
        db.tip().orElseThrow().hash(),
        "strict Praos keeps our equal-height tip (the winning VRF) — unchanged");
  }

  @Test
  @Timeout(15)
  void withoutTheAbandonPolicyAStrictlyPreferredEqualHeightCandidateStillCommits(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] ancestor = db.tip().orElseThrow().hash();
    byte[] ourForge4 = hdr(4, OUR_FORGE_SLOT, ancestor, 0x40);
    db.addBlock(toBlock(ourForge4));

    // The candidate's VRF (0x30) is numerically SMALLER than ours (0x40) at equal height inside the
    // window, so strict Praos prefers it — the commit guard must still admit this ordinary switch.
    byte[] net4 = hdr(4, NET_SLOT, ancestor, 0x30);
    FetchPeer session = new FetchPeer(db, net4, null);
    MultiPeerFollower f = follower(db, session, /* abandon= */ false);
    wire(f, ancestor, net4, session);

    f.selectAndMaybeSwitch();

    assertArrayEquals(
        hashOf(net4),
        db.tip().orElseThrow().hash(),
        "a strictly-preferred candidate still commits on the strict path");
  }
}
