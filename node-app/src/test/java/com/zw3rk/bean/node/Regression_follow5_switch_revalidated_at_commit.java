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
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for FOLLOW-5 (2026-07-13 deep review §A) — a chain switch decided against a snapshot of
 * our tip must be RE-VALIDATED against the tip at commit time, so a forge that lands during the (up
 * to 4 s) body fetch is not rolled off without the equal-height VRF tie-break.
 *
 * <p><b>The bug.</b> {@code selectAndMaybeSwitch} snapshots {@code ourTip}, then spends up to 4 s
 * fetching bodies before {@code coordinator.reorg} commits. {@code ForgeLoop.addBlock} is not under
 * {@code selectionMonitor}, so bean can forge H+1 on tip H while a switch to a peer's H+1 (decided
 * against the OLD tip H) is in flight — the reorg then rolls bean's fresh forge off <b>without</b>
 * running the equal-height VRF tie-break against it.
 *
 * <p><b>The fix.</b> Re-read the tip immediately before the reorg commit and abort (a benign {@link
 * ChainSelection.Outcome#KEPT}) unless {@code order.preferCandidate(currentTip, candidateTip)} still
 * holds. A commit guard threaded into {@code executeReport} does this; the follow computes the guard
 * from the live chain tip and the selection's {@link ChainOrder}.
 */
final class Regression_follow5_switch_revalidated_at_commit {

  private static final com.zw3rk.bean.network.protocols.Tip ANY_TIP =
      new com.zw3rk.bean.network.protocols.Tip(Point.ORIGIN, 0);

  /** A session that, when its bodies are fetched, forges OUR competing block first (the race). */
  private static final class ForgeDuringFetchPeer implements MultiPeerFollower.PeerSession {
    private final ChainDb db;
    private final byte[] ourCompetingNs8; // added to db during the fetch (the forge slipping in)
    private final byte[] candidateBareForBody; // the peer's block whose body we serve
    private final AtomicBoolean forged = new AtomicBoolean();

    ForgeDuringFetchPeer(ChainDb db, byte[] ourCompetingNs8, byte[] candidateBare) {
      this.db = db;
      this.ourCompetingNs8 = ourCompetingNs8;
      this.candidateBareForBody = candidateBare;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.Done();
    }

    @Override
    public ChainSyncMessage requestNext() {
      return new ChainSyncMessage.Done();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      // The forge lands on our tip DURING the reorg body fetch (ForgeLoop.addBlock, off
      // selectionMonitor) — advancing our tip to an equal-height competing block.
      if (forged.compareAndSet(false, true)) {
        db.addBlock(toBlock(ourCompetingNs8));
      }
      return List.of(conwayBlock(candidateBareForBody));
    }

    @Override
    public void close() {}
  }

  @Test
  @Timeout(15)
  void aSwitchDecidedAgainstANowStaleTipIsAbortedAtCommit(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // our tip = block 3 at slot 300
    byte[] tip3 = db.tip().orElseThrow().hash();

    // The peer's candidate: block 4 at slot 410 (H+1) — preferred over our block 3 by length, so it
    // wins selection while our tip is still block 3.
    byte[] candidate4Ns8 = hdr(4, 410, tip3, 0x4A);
    byte[] candidate4Bare = BlockHeader.decode(candidate4Ns8).rawHeader();

    // Our own forge: block 4 at slot 400 (H+1) — an equal-height competing sibling. It is 10 slots
    // from the candidate (> the Conway RestrictedVRFTiebreaker window of 5), so the two are
    // INCOMPARABLE and preferCandidate(ours, candidate) is false — the switch must abort.
    byte[] ourBlock4Ns8 = hdr(4, 400, tip3, 0x40);
    byte[] ourBlock4Hash = hashOf(ourBlock4Ns8);

    ForgeDuringFetchPeer session = new ForgeDuringFetchPeer(db, ourBlock4Ns8, candidate4Bare);

    MultiPeerFollower f =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(true),
            8,
            addr -> session,
            Point.ORIGIN,
            0L);

    // Register the peer's candidate fragment (anchored at our tip 3, extended to block 4) + session,
    // as the live follow would, then run one selection pass.
    CandidateFragment frag = new CandidateFragment(tip3, header -> true, 2160);
    frag.extend(BlockHeader.decode(candidate4Ns8));
    f.registry().register("P", frag);
    f.putSessionForTest("P", session);

    f.selectAndMaybeSwitch();

    // THE FIX: the guard re-read the tip (now our freshly forged block 4) before committing and
    // aborted the switch — our forge is kept, NOT rolled off without the VRF tie-break. Before the
    // fix, coordinator.reorg rolled our block 4 off and adopted the peer's block 4 (tip == candidate).
    assertEquals(4, db.tip().orElseThrow().blockNo(), "the tip is at block 4 either way");
    assertArrayEquals(
        ourBlock4Hash,
        db.tip().orElseThrow().hash(),
        "our fresh forge is kept — a switch decided against the stale tip is aborted at commit"
            + " (FOLLOW-5)");
    assertFalse(
        java.util.Arrays.equals(hashOf(candidate4Ns8), db.tip().orElseThrow().hash()),
        "the peer's equal-height block did NOT roll our forge off without the VRF tie-break");
  }
}
