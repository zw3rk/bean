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

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.MultiPeerSelection.StaleForkReanchorMode;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (rule 9) for the leios sustained-load tip-freeze wedge — RCA
 * lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md (§3 mechanism, §6 Fix 1). On
 * the leios producer path (20 pools ⇒ bean out-forges the sparse net), bean can freeze on a
 * strictly-HIGHER-block-number PRIVATE fork: {@link MultiPeerSelection#bestPeer} keeps it (clause-1
 * longest-chain is false — bean is higher; clause-2 equal-height abandon does not fire — bean is
 * not equal), and the forge veto only stops bean EXTENDING it. So the adopt path had no active
 * escape — bean stayed frozen (17 min live) until the sparse network organically out-grew it by
 * block-number.
 *
 * <p><b>Fix 1</b> is an adopt-side "stale-own-fork active re-anchor": when bean's tip is a
 * strictly-higher private fork AND bean is far behind wall-clock AND a sustained delivery-drought
 * holds AND a fetchable network candidate has a fresher final slot, re-anchor to that candidate — a
 * normal reorg to its stored common ancestor (exactly the passive {@code depth=394} recovery,
 * triggered actively). Flag-gated {@code
 * -Dcardano.bean.follow.staleForkReanchor=off|monitor|enforce}, default OFF.
 *
 * <p>This drives the REAL follower ({@code selectAndMaybeSwitch} → the real {@link
 * ChainDbReorgExecutor} + {@link ReorgCoordinator}) over a real {@link ChainDb} with {@code
 * abandonOwnForkAtEqualHeight=true} (a no-op ledger sink — the assertion is on the chain-store tip,
 * i.e. the fork-choice decision, as in the {@code Regression_follow*} cluster). It seeds bean with
 * a 5-block private fork (tip block 8) above a common ancestor (block 3), and a peer candidate
 * strictly SHORTER by block-number (block 7) but FRESHER by final slot (560 &gt; 350) with bean far
 * behind wall-clock and a sustained drought.
 *
 * <ul>
 *   <li><b>MONITOR (the wedge, pre-enforce)</b>: {@code bestPeer} keeps bean's fork; the escape
 *       logs only — the tip never advances (block 8), the freeze reproduced.
 *   <li><b>ENFORCE (the fix)</b>: the follower re-anchors to the fresher candidate — the tip
 *       advances to block 7.
 *   <li><b>Guards (#175)</b>: it does NOT fire when bean is near the tip (not far behind
 *       wall-clock), nor when the candidate is a stale sibling (not fresher by final slot).
 * </ul>
 */
final class Regression_leios_stale_own_fork_reanchor {

  /** Bean's tip after seeding the 5-block private fork: block 8 at slot 350. */
  private static final long BEAN_FORK_TIP_BLOCK = 8;

  /**
   * The network candidate's tip: block 7 at slot 560 (strictly shorter, but fresher final slot).
   */
  private static final long NET_TIP_BLOCK = 7;

  private static final long NET_TIP_SLOT = 560;

  /** A peer session that serves the network fork's block bodies for the reorg fetch. */
  private static final class FetchPeer extends SplitPeerSessionAdapter {
    private final List<byte[]> bodies;

    FetchPeer(List<byte[]> networkNs8) {
      this.bodies = new ArrayList<>();
      for (byte[] ns8 : networkNs8) {
        bodies.add(conwayBlock(BlockHeader.decode(ns8).rawHeader()));
      }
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
      return bodies; // the whole strictly-shorter-but-fresher suffix, in order
    }

    @Override
    public void close() {}
  }

  /**
   * Seed bean's 5-block private fork (blocks 4..8, vrf tag 0x40, slots 310..350) above the common
   * ancestor block 3, and return the common ancestor hash. Bean's tip becomes block 8 at slot 350.
   */
  private static byte[] seedBeanPrivateFork(ChainDb db, byte[] ancestorHash) {
    byte[] prev = ancestorHash;
    long slot = 310;
    for (long n = 4; n <= BEAN_FORK_TIP_BLOCK; n++) {
      byte[] h = hdr(n, slot, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = hashOf(h);
      slot += 10;
    }
    return ancestorHash;
  }

  /**
   * Build the network fork's ns8 headers (blocks 4..lastBlock, vrf tag 0x4A) above the common
   * ancestor, with final slots {@code finalSlot} down to {@code finalSlot-20*(count-1)}. The last
   * header's slot is {@code finalSlot}.
   */
  private static List<byte[]> networkFork(byte[] ancestorHash, long lastBlock, long finalSlot) {
    long count = lastBlock - 3; // blocks 4..lastBlock
    long firstSlot = finalSlot - 20 * (count - 1);
    List<byte[]> out = new ArrayList<>();
    byte[] prev = ancestorHash;
    long slot = firstSlot;
    for (long n = 4; n <= lastBlock; n++) {
      byte[] h = hdr(n, slot, prev, 0x4A);
      out.add(h);
      prev = hashOf(h);
      slot += 20;
    }
    return out;
  }

  private static MultiPeerFollower follower(
      ChainDb db, FetchPeer session, StaleForkReanchorMode mode, LongSupplier wallClockSlot) {
    MultiPeerConfig config =
        MultiPeerConfig.builder().wallClockSlot(wallClockSlot).staleForkReanchor(mode).build();
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new FollowRegressionSupport.NoopSink()),
        // The no-relay multi-peer PRODUCER selection (abandon ON) — the only path Fix 1 arms on.
        new MultiPeerSelection(ChainOrder.conway(), /* abandonOwnForkAtEqualHeight= */ true),
        validatorFactory(true),
        8,
        addr -> session,
        Point.ORIGIN,
        0L,
        config);
  }

  /** Register the network candidate fragment + session and prime a 60 s delivery-drought. */
  private static void wire(
      MultiPeerFollower f, byte[] ancestorHash, List<byte[]> networkNs8, FetchPeer session) {
    CandidateFragment frag = new CandidateFragment(ancestorHash, header -> true, 2160);
    for (byte[] ns8 : networkNs8) {
      frag.extend(BlockHeader.decode(ns8));
    }
    f.registry().register("P", frag);
    f.putSessionForTest("P", session);
    // A sustained delivery-drought: the last peer-fetched adoption was 60 s ago (≥ the 45 s
    // window).
    f.primeDeliveryDroughtForTest(System.currentTimeMillis() - 60_000, 3);
  }

  // ------------------------------------------------------------------ ENFORCE: the fix (GREEN)

  @Test
  @Timeout(15)
  void enforceReanchorsOffTheStaleHigherOwnForkToTheFresherCandidate(
      @TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // common ancestor: blocks 0..3 (tip block 3 at slot 300)
    byte[] ancestor = db.tip().orElseThrow().hash();
    seedBeanPrivateFork(db, ancestor); // bean tip → block 8 at slot 350 (strictly higher)
    assertEquals(
        BEAN_FORK_TIP_BLOCK, db.tip().orElseThrow().blockNo(), "precondition: bean at block 8");

    List<byte[]> networkNs8 =
        networkFork(ancestor, NET_TIP_BLOCK, NET_TIP_SLOT); // block 7 @ slot 560
    FetchPeer session = new FetchPeer(networkNs8);
    MultiPeerFollower f = follower(db, session, StaleForkReanchorMode.ENFORCE, () -> 5000L);
    wire(f, ancestor, networkNs8, session);

    f.selectAndMaybeSwitch();

    // THE FIX: the adopt-side escape actively re-anchored bean off its strictly-higher stale fork
    // onto the fresher (block 7) network candidate — the tip regressed by block-number but advanced
    // in slot, exactly the passive depth-394 recovery, triggered actively.
    assertEquals(
        NET_TIP_BLOCK,
        db.tip().orElseThrow().blockNo(),
        "enforce re-anchored to the fresher network candidate (block 7)");
    assertArrayEquals(
        hashOf(networkNs8.get(networkNs8.size() - 1)),
        db.tip().orElseThrow().hash(),
        "the tip is the network fork's block 7, not bean's orphaned fork");
  }

  // ------------------------------------------------------------------ MONITOR: the wedge
  // (RED-shape)

  @Test
  @Timeout(15)
  void monitorLogsButDoesNotActSoTheTipStaysFrozen(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] ancestor = db.tip().orElseThrow().hash();
    seedBeanPrivateFork(db, ancestor);

    List<byte[]> networkNs8 = networkFork(ancestor, NET_TIP_BLOCK, NET_TIP_SLOT);
    FetchPeer session = new FetchPeer(networkNs8);
    MultiPeerFollower f = follower(db, session, StaleForkReanchorMode.MONITOR, () -> 5000L);
    wire(f, ancestor, networkNs8, session);

    f.selectAndMaybeSwitch();

    // MONITOR logs a would-re-anchor line but MUST NOT act — the wedge persists (bean keeps its own
    // strictly-higher fork). This is the pre-enforce behaviour the operator soaks before flipping.
    assertEquals(
        BEAN_FORK_TIP_BLOCK,
        db.tip().orElseThrow().blockNo(),
        "monitor never re-anchors — the tip stays on bean's private fork (block 8)");
  }

  // ------------------------------------------------------------------ #175 guard: near the tip

  @Test
  @Timeout(15)
  void enforceDoesNotFireWhenBeanIsNotFarBehindWallClock(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] ancestor = db.tip().orElseThrow().hash();
    seedBeanPrivateFork(db, ancestor);

    List<byte[]> networkNs8 = networkFork(ancestor, NET_TIP_BLOCK, NET_TIP_SLOT);
    FetchPeer session = new FetchPeer(networkNs8);
    // Wall-clock only 10 slots ahead of bean's tip (350) — gap 10 ≪ 270, so bean is NOT far behind:
    // a near-tip higher fork must NEVER be abandoned (the #175 anti-churn guard), even under
    // enforce.
    MultiPeerFollower f = follower(db, session, StaleForkReanchorMode.ENFORCE, () -> 360L);
    wire(f, ancestor, networkNs8, session);

    f.selectAndMaybeSwitch();

    assertEquals(
        BEAN_FORK_TIP_BLOCK,
        db.tip().orElseThrow().blockNo(),
        "near the tip (not far behind wall-clock) ⇒ keep our higher fork — no churn (#175)");
  }

  // ------------------------------------------------------------------ #175 guard: stale sibling

  @Test
  @Timeout(15)
  void enforceDoesNotFireForAStaleSiblingNotFresherBySlot(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] ancestor = db.tip().orElseThrow().hash();
    seedBeanPrivateFork(db, ancestor); // bean tip block 8 at slot 350

    // A strictly-shorter candidate whose FINAL slot (340) is OLDER than bean's tip (350) — a stale
    // sibling, not fresher network activity. Re-anchoring onto it would be exactly the churn #175
    // forbids, so the escape must keep our fork even though bean is far behind wall-clock.
    List<byte[]> staleNs8 = networkFork(ancestor, NET_TIP_BLOCK, 340);
    FetchPeer session = new FetchPeer(staleNs8);
    MultiPeerFollower f = follower(db, session, StaleForkReanchorMode.ENFORCE, () -> 5000L);
    wire(f, ancestor, staleNs8, session);

    f.selectAndMaybeSwitch();

    assertEquals(
        BEAN_FORK_TIP_BLOCK,
        db.tip().orElseThrow().blockNo(),
        "a stale sibling (candidate not fresher by final slot) ⇒ keep our fork (#175)");
  }
}
