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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for DEF-01 against #183 (LF-2) / #184 (LF-3): a <b>held</b> trusted-seed re-anchor
 * must END the selection tick — it must never fall through to the next-best candidate.
 *
 * <p><b>The defect.</b> DEF-01 (R-M1b/c) made every non-{@code SWITCHED} outcome in {@link
 * MultiPeerFollower#selectAndMaybeSwitch} drop the peer from {@code remainingTips} and retry the
 * next-best candidate in the SAME tick. That is right for {@code CANNOT_FETCH} (the peer refused
 * bodies — try another), but wrong for exactly one case: a trusted-seed re-anchor that HELD.
 *
 * <p>When a candidate's chain forks deeper than {@code k}, {@link
 * TrustedPeerReanchorPolicy#onDeepFork} returns {@code REANCHOR} for an operator-trusted seed (it
 * is never banned — banning the seed is the #183 wedge). {@code reAnchorToTrustedPeer} then either
 * adopts ({@code SWITCHED}) or HOLDS ({@code REJECTED_TOO_DEEP}); its documented contract for the
 * hold is to wait — it "holds without banning, letting the reconnect / multi-point re-intersect
 * (#67) re-anchor the fragment shallower over the following ticks". Falling through defeats that
 * wait twice over: the seed has just been removed from {@code remainingTips}, so {@link
 * TrustedPeerReanchorPolicy#preferTrustedSeedAtEqualHeight} can no longer redirect to it, and the
 * next candidate may be the UNTRUSTED peer holding the equal-height sibling fork that #184 (LF-3)
 * exists to refuse. Adopting it strands bean on the minority fork the seed was about to pull it
 * off — the #183 wedge, re-entered through the fall-through.
 *
 * <p><b>The scenario driven here</b> is the live one, end to end through the real tick:
 *
 * <ul>
 *   <li>bean's chain store holds blocks 0..4, all descending from the (unstored) snapshot anchor —
 *       bean's minority fork.
 *   <li>Peer A is the operator-TRUSTED seed ({@code --peers}). It intersects at the snapshot anchor
 *       and offers a competing canonical history 0'..8' from there. The common ancestor is not a
 *       stored block (it settled off the store), so both the k-bounded reorg and the trusted deep
 *       re-anchor refuse it: {@code REJECTED_TOO_DEEP} → the re-anchor HOLDS, awaiting a shallower
 *       re-intersect.
 *   <li>Peer B is UNTRUSTED. It extends bean's own tip to block 8 — the equal-height sibling of the
 *       seed's 8', and perfectly adoptable.
 * </ul>
 *
 * <p>With the guard, the tick ends at the held re-anchor and bean's tip is unchanged (block 4),
 * waiting for the seed to re-intersect shallower. Without it, the tick falls through and commits
 * peer B's minority-fork extension to block 8.
 */
final class Regression_def01_held_reanchor_does_not_fall_through {

  private static final String SEED = "peer-a-trusted-seed";
  private static final String UNTRUSTED = "peer-b-untrusted";

  /** The snapshot/bootstrap anchor bean was seeded from: offered, agreed on, but NOT stored. */
  private static final byte[] SNAPSHOT_HASH = filled(32, 0x11);

  private static final Point SNAPSHOT_POINT = Point.at(0, SNAPSHOT_HASH);

  private static final byte[] ISSUER = filled(32, 0xA0);

  /** Advertised far ahead of every scripted header, so only AwaitReply flushes the buffered run. */
  private static final Tip SEED_TIP = new Tip(Point.at(50_000, filled(32, 0xA1)), 8);

  private static final Tip UNTRUSTED_TIP = new Tip(Point.at(50_000, filled(32, 0xB1)), 8);

  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  @Test
  @Timeout(60)
  @DisplayName(
      "a HELD trusted-seed re-anchor ends the tick — it never falls through to an untrusted peer's"
          + " equal-height sibling fork (DEF-01 / #183 / #184)")
  void heldTrustedSeedReanchorEndsTheTickInsteadOfAdoptingTheUntrustedSibling(
      @TempDir java.nio.file.Path dir) throws Exception {
    // bean's own (minority-fork) chain: blocks 0..4, descending from the unstored snapshot anchor.
    // M3: production positions the snapshot anchor (FullNodeMain.openChainDb: the snapshot tip is
    // the bootstrap parent); a hash-only anchor is refused. Block -1 at slot 0, so block 0 follows.
    ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            2160,
            new com.zw3rk.bean.storage.ChainExtension.Parent(-1, 0, SNAPSHOT_HASH),
            false);
    byte[] prev = SNAPSHOT_HASH;
    for (int n = 0; n <= 4; n++) {
      byte[] h = hdr(n, 100L * (n + 1), prev, 0x40);
      assertTrue(db.addBlock(toBlock(h)), "our block " + n + " links and is stored");
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] ourTipHash = db.tip().orElseThrow().hash(); // block 4, slot 500
    assertEquals(4, db.tip().orElseThrow().blockNo(), "bean starts on its own fork at block 4");

    // Peer A (TRUSTED seed): a competing canonical history 0'..8' anchored at the SNAPSHOT point,
    // i.e. forking below every block bean holds. The common ancestor is not a stored block, so the
    // deep re-anchor cannot complete and must HOLD.
    List<byte[]> seedChain = new ArrayList<>();
    byte[] seedPrev = SNAPSHOT_HASH;
    for (int n = 0; n <= 8; n++) {
      byte[] h = hdr(n, 100L * n + 150, seedPrev, 0x41);
      seedChain.add(h);
      seedPrev = BlockHeader.decode(h).headerHash();
    }

    // Peer B (UNTRUSTED): a plain forward extension of bean's OWN tip to block 8 — the seed's
    // equal-height sibling, and adoptable in one shallow reorg.
    List<byte[]> untrustedChain = new ArrayList<>();
    byte[] untrustedPrev = ourTipHash;
    for (int n = 5; n <= 8; n++) {
      byte[] h = hdr(n, 100L * (n + 1), untrustedPrev, 0x42);
      untrustedChain.add(h);
      untrustedPrev = BlockHeader.decode(h).headerHash();
    }

    CountDownLatch untrustedRegistered = new CountDownLatch(1);
    AtomicBoolean releaseUntrusted = new AtomicBoolean(false);

    List<ChainSyncMessage> seedScript = new ArrayList<>();
    seedScript.add(new ChainSyncMessage.RollBackward(SNAPSHOT_POINT, SEED_TIP));
    seedChain.forEach(h -> seedScript.add(new ChainSyncMessage.RollForward(h, SEED_TIP)));
    seedScript.add(new ChainSyncMessage.AwaitReply()); // → flush → the ONE selection tick
    ScriptedPeer seedPeer =
        new ScriptedPeer(SNAPSHOT_POINT, SEED_TIP, seedScript, ChainSyncMessage.Done::new);

    List<ChainSyncMessage> untrustedScript = new ArrayList<>();
    untrustedScript.add(
        new ChainSyncMessage.RollBackward(Point.at(500, ourTipHash), UNTRUSTED_TIP));
    untrustedChain.forEach(
        h -> untrustedScript.add(new ChainSyncMessage.RollForward(h, UNTRUSTED_TIP)));
    ScriptedPeer untrustedPeer =
        new ScriptedPeer(
            Point.at(500, ourTipHash),
            UNTRUSTED_TIP,
            untrustedScript,
            // Script exhausted ⇒ every header is on the fragment. Hold the session open (so the
            // candidate is live for the seed's tick) without ever sending AwaitReply — which would
            // flush and run a tick of its own. Teardown drops the connection instead of flushing.
            () -> {
              untrustedRegistered.countDown();
              while (!releaseUntrusted.get()) {
                sleepMillis(1);
              }
              throw new IllegalStateException("peer B dropped the connection (test teardown)");
            });

    Map<String, MultiPeerFollower.PeerSession> sessions =
        Map.of(SEED, seedPeer, UNTRUSTED, untrustedPeer);

    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            sessions::get,
            SNAPSHOT_POINT,
            0L,
            MultiPeerConfig.builder()
                .activeSlotsPerSecond(0.05)
                .seedPeers(Set.of(SEED)) // peer A is an operator trust anchor (--peers)
                .build());

    Thread untrustedThread =
        Thread.ofVirtual().start(() -> follower.runPeer(UNTRUSTED, () -> !releaseUntrusted.get()));
    assertTrue(
        untrustedRegistered.await(30, TimeUnit.SECONDS), "peer B registered its candidate chain");

    // Preconditions: both candidates are live, equal height (block 8), and both out-score our tip.
    Map<String, SelectView> tipsBefore = follower.registry().candidateTips();
    assertEquals(8, tipsBefore.get(UNTRUSTED).blockNo(), "peer B offers block 8");

    // ONE selection tick, driven by the trusted seed's AwaitReply flush.
    follower.runPeer(SEED, () -> !seedPeer.drained());

    // (1) The tick did NOT fall through: bean's tip is untouched, the untrusted sibling unadopted.
    assertEquals(
        4,
        db.tip().orElseThrow().blockNo(),
        "the held trusted-seed re-anchor ended the tick — peer B's equal-height sibling fork was"
            + " NOT adopted");
    assertArrayEquals(
        ourTipHash, db.tip().orElseThrow().hash(), "the committed tip is still bean's block 4");

    // (2) ...and it ended for the RIGHT reason: the seed's re-anchor was ATTEMPTED and HELD.
    //     (A fall-through would have adopted peer B, which clears this stamp to null.)
    MultiPeerFollower.AdoptOutcomeStamp stuck = follower.lastAdoptStuckOutcome();
    assertNotNull(stuck, "the tick recorded a non-adopting outcome");
    assertEquals(SEED, stuck.peer(), "the held outcome belongs to the trusted seed");
    assertEquals(
        ChainSelection.Outcome.REJECTED_TOO_DEEP,
        stuck.outcome(),
        "the trusted deep re-anchor HELD (never banned, never adopted)");

    // (3) #183 invariant, still intact: the seed is never banned for its deep fork.
    assertFalse(follower.registry().isBanned(SEED), "the operator-trusted seed is never banned");

    releaseUntrusted.set(true);
    untrustedThread.join(30_000);
    db.close();
  }

  // ------------------------------------------------------------------ scripted peer + fixtures

  /**
   * A scripted ChainSync peer: a fixed intersection, a queue of replies, and a supplier consulted
   * once the queue drains (a peer either says {@code Done} or holds the session open).
   */
  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final Tip advertisedTip;
    private final ArrayDeque<ChainSyncMessage> queue;
    private final Supplier<ChainSyncMessage> whenDrained;
    private final List<byte[]> streamed = new ArrayList<>();

    ScriptedPeer(
        Point intersect,
        Tip advertisedTip,
        List<ChainSyncMessage> script,
        Supplier<ChainSyncMessage> whenDrained) {
      this.intersect = intersect;
      this.advertisedTip = advertisedTip;
      this.queue = new ArrayDeque<>(script);
      this.whenDrained = whenDrained;
    }

    boolean drained() {
      return queue.isEmpty();
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(intersect, advertisedTip);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      if (queue.isEmpty()) {
        return whenDrained.get();
      }
      ChainSyncMessage msg = queue.removeFirst();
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
          out.add(bodyFor(h));
        }
      }
      return out;
    }

    @Override
    public void close() {}
  }

  private static void sleepMillis(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private static byte[] bodyFor(BlockHeader h) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(com.zw3rk.bean.network.protocols.blockfetch.BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(h.rawHeader())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash, vrf))
        .toByteArray();
  }

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, new byte[] {0x01});
  }

  private static Supplier<PeerHeaderValidator> validatorFactory() {
    return () ->
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> true,
            2160);
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
