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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the <b>adopt-stuck</b> failure class (the leios producer that silently stranded
 * ~223 blocks behind): peers advertise and validate a strictly longer chain, but bean cannot ADOPT
 * it (a body-hash VERIFY-FAIL / short fetch surfaced as {@code CANNOT_FETCH}), so the adopted tip
 * freezes while the peers advance past us. Before this fix NOTHING alarmed: the {@link
 * FollowStallWatchdog} and the partition watch key on delivery droughts (no peer offering / zero
 * network deliveries), but here a longer chain WAS on offer — bean just kept rejecting its bodies —
 * and the #177 fast peer-ahead watchdog only reconnects (futile against a deterministic reject, and
 * silent).
 *
 * <p>The fix: a fourth, adopt-keyed watchdog ({@link AdoptStuckWatchdog}) fires when a peer is
 * meaningfully ahead AND our adopts keep failing (a recent {@code CANNOT_FETCH}) for a sustained
 * window without our adopted tip advancing. It raises a loud, DISTINCT alarm and publishes a
 * queryable gauge ({@link MultiPeerFollower#adoptStuckState()}); it does NOT auto-reconnect (a
 * validation/codec reject fails identically after any restart). These tests drive the REAL follow
 * path ({@code runPeer} → {@code selectAndMaybeSwitch}) to produce the genuine inputs, then drive
 * the loop's {@link MultiPeerFollower#adoptStuckTick} with a synthetic clock (the exact pattern the
 * partition regression uses — the timing math is identical at test speed).
 */
final class Regression_adopt_stuck_watchdog {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  // A short adopt-stuck window for the tests: the timing decision is identical to the live 120 s
  // window, just crossed within one synthetic tick (mirrors the partition regression's approach).
  private static final long TEST_WINDOW = 1_000;
  private static final long TEST_LEAD = MultiPeerFollower.ADOPT_STUCK_LEAD_THRESHOLD;

  /**
   * THE GAP (red before the fix): a peer streams + validates a chain three blocks ahead of ours,
   * but every body fetch fails ({@code CANNOT_FETCH}). Our tip stays frozen while the peer is ahead
   * — and before the fix nothing surfaced it. The follow path records the {@code CANNOT_FETCH};
   * once the sustained-stuck window elapses the adopt-stuck alarm MUST fire and publish the stuck
   * gauge.
   */
  @Test
  @Timeout(30)
  void peersAdvanceButWeCannotAdopt_alarmFiresAndStatePublished(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] tip3 = db.tip().orElseThrow().hash(); // our frozen tip, block 3
    byte[] h4 = hdr(4, 400, tip3, 0x40);
    byte[] h5 = hdr(5, 500, BlockHeader.decode(h4).headerHash(), 0x40);
    byte[] h6 = hdr(6, 600, BlockHeader.decode(h5).headerHash(), 0x40);

    // The peer offers blocks 4,5,6 (a validated chain +3 ahead) but serves NO bodies — every fetch
    // comes up short ⇒ CANNOT_FETCH, so the fragment holds block 6 while our tip stays at block 3.
    ScriptedPeer peer =
        streamingPeer(
            Point.at(300, tip3),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip3), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.RollForward(h6, ANY_TIP),
                new ChainSyncMessage.AwaitReply()),
            /* serveBodies= */ false);

    MultiPeerFollower follower = follower(db, peer);
    follower.runPeer("peerAhead", () -> !peer.drained());

    // The follow path produced the exact inputs the adopt-stuck watchdog keys on: our tip is frozen
    // at block 3, the peer's validated candidate reached block 6, and the last adopt outcome is a
    // fetch/verify failure.
    assertEquals(3, db.tip().orElseThrow().blockNo(), "our adopted tip stayed frozen at block 3");
    assertEquals(6, follower.bestCandidateBlockNo(), "the peer's validated candidate reached 6");
    MultiPeerFollower.AdoptOutcomeStamp last = follower.lastAdoptStuckOutcome();
    assertNotNull(last, "a non-adopting outcome was recorded");
    assertEquals(
        ChainSelection.Outcome.CANNOT_FETCH,
        last.outcome(),
        "the outcome is a fetch/verify failure");

    // Before the fix: nothing consumed those inputs. Now drive the loop's adopt-stuck tick with a
    // synthetic clock anchored to the recorded failure. Peer +3 ahead, tip frozen.
    long frozenTv = db.tipVersion();
    long t0 = last.atMillis();
    AdoptStuckWatchdog wd = new AdoptStuckWatchdog(TEST_WINDOW, TEST_LEAD, frozenTv, t0);

    // Within the window ⇒ building, no fire, nothing published yet.
    assertFalse(
        follower.adoptStuckTick(wd, frozenTv, 3, 6, true, t0 + TEST_WINDOW),
        "still within the sustained-stuck window ⇒ no fire");
    assertNull(follower.adoptStuckState(), "nothing published while the stuck is still building");

    // Past the window with the peer still ahead and adopts still failing ⇒ the alarm FIRES.
    assertTrue(
        follower.adoptStuckTick(wd, frozenTv, 3, 6, true, t0 + TEST_WINDOW + 1),
        "peer +3 ahead, tip frozen past the window, adopts failing ⇒ ADOPT-STUCK fires");
    MultiPeerFollower.AdoptStuckState published = follower.adoptStuckState();
    assertNotNull(published, "the stuck gauge is published for external monitoring");
    assertTrue(published.stuck(), "gauge reads STUCK");
    assertEquals(3, published.ourTipBlockNo(), "names the frozen tip block");
    assertEquals(6, published.bestPeerBlockNo(), "names the peer's advertised height");
    assertEquals(
        ChainSelection.Outcome.CANNOT_FETCH,
        published.lastOutcome(),
        "names the last adopt outcome (a fetch/verify reject, not a reconnect problem)");
    db.close();
  }

  /**
   * GUARDRAIL: a successful adoption clears the failing state, so the watchdog (and the gauge)
   * recover the instant we make progress — a peer ahead afterwards does not re-fire on a stale
   * failure.
   */
  @Test
  @Timeout(30)
  void successfulAdoptionClearsTheFailingState(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] tip3 = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip3, 0x40);
    byte[] h5 = hdr(5, 500, BlockHeader.decode(h4).headerHash(), 0x40);

    ScriptedPeer peer =
        streamingPeer(
            Point.at(300, tip3),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip3), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.AwaitReply()),
            /* serveBodies= */ true);

    MultiPeerFollower follower = follower(db, peer);
    follower.runPeer("peerGood", () -> !peer.drained());

    assertEquals(5, db.tip().orElseThrow().blockNo(), "we adopted the peer's chain to block 5");
    assertNull(
        follower.lastAdoptStuckOutcome(),
        "a SWITCHED adoption cleared the failing outcome to null");

    // Even a peer ahead + a long-elapsed window cannot fire: adoptFailing is false (no recent
    // CANNOT_FETCH), so the alarm stays silent — recovery is real.
    long tv = db.tipVersion();
    AdoptStuckWatchdog wd = new AdoptStuckWatchdog(TEST_WINDOW, TEST_LEAD, tv, 0L);
    assertFalse(
        follower.adoptStuckTick(wd, tv, 5, 9, true, 10 * TEST_WINDOW),
        "no recent fetch/verify failure ⇒ never adopt-stuck, even with a peer ahead");
    assertNull(follower.adoptStuckState(), "the gauge never went stuck");
    db.close();
  }

  /**
   * GUARDRAIL (the two classes never mask each other): the delivery-drought shape — no peer
   * offering a chain ahead of us — is the PARTITION watchdog's class, not this one. Even with a
   * recent CANNOT_FETCH recorded, adopt-stuck stays silent while no peer is ahead, so it can never
   * false-fire on a quiet/partitioned follow.
   */
  @Test
  @Timeout(30)
  void deliveryDroughtDoesNotTripAdoptStuck_partitionOwnsIt(@TempDir java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] tip3 = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip3, 0x40);
    byte[] h5 = hdr(5, 500, BlockHeader.decode(h4).headerHash(), 0x40);
    byte[] h6 = hdr(6, 600, BlockHeader.decode(h5).headerHash(), 0x40);

    // Reuse the failing-body peer to record a genuine CANNOT_FETCH via the real follow path.
    ScriptedPeer peer =
        streamingPeer(
            Point.at(300, tip3),
            List.of(
                new ChainSyncMessage.RollBackward(Point.at(300, tip3), ANY_TIP),
                new ChainSyncMessage.RollForward(h4, ANY_TIP),
                new ChainSyncMessage.RollForward(h5, ANY_TIP),
                new ChainSyncMessage.RollForward(h6, ANY_TIP),
                new ChainSyncMessage.AwaitReply()),
            /* serveBodies= */ false);
    MultiPeerFollower follower = follower(db, peer);
    follower.runPeer("peer", () -> !peer.drained());
    assertNotNull(follower.lastAdoptStuckOutcome(), "a CANNOT_FETCH is on record");

    // But NO peer is ahead now (the delivery-drought / partition shape: bestPeer level with us).
    // Adopt-stuck must NOT fire — that class belongs to the partition (delivery-drought) watchdog.
    long frozenTv = db.tipVersion();
    long t0 = follower.lastAdoptStuckOutcome().atMillis();
    AdoptStuckWatchdog wd = new AdoptStuckWatchdog(TEST_WINDOW, TEST_LEAD, frozenTv, t0);
    assertFalse(
        follower.adoptStuckTick(wd, frozenTv, 3, 3, true, t0 + 100 * TEST_WINDOW),
        "no peer ahead (delivery-drought shape) ⇒ adopt-stuck stays silent; partition owns it");
    assertNull(follower.adoptStuckState(), "no adopt-stuck gauge published on the drought shape");
    db.close();
  }

  // ── harness (mirrors the MultiPeerFollowerTest / partition-regression header shape)
  // ─────────────

  private MultiPeerFollower follower(ChainDb db, MultiPeerFollower.PeerSession peer) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        address -> peer, // the single scripted peer runPeer connects to
        Point.ORIGIN,
        0L,
        MultiPeerConfig.builder().activeSlotsPerSecond(0.05).build());
  }

  /**
   * A peer that answers the intersect, streams the scripted RollForwards (recording each streamed
   * header), then either serves matching bodies ({@code serveBodies}) or serves NONE (a short fetch
   * ⇒ CANNOT_FETCH). The caller ends {@code runPeer} via {@link ScriptedPeer#drained()} when the
   * script runs out.
   */
  private ScriptedPeer streamingPeer(
      Point intersect, List<ChainSyncMessage> script, boolean serveBodies) {
    return new ScriptedPeer(intersect, new java.util.ArrayDeque<>(script), serveBodies);
  }

  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final java.util.ArrayDeque<ChainSyncMessage> queue;
    private final List<byte[]> streamed = new ArrayList<>();
    private final boolean serveBodies;

    ScriptedPeer(
        Point intersect, java.util.ArrayDeque<ChainSyncMessage> queue, boolean serveBodies) {
      this.intersect = intersect;
      this.queue = queue;
      this.serveBodies = serveBodies;
    }

    /** Whether the scripted messages have all been consumed (the {@code runPeer} stop signal). */
    boolean drained() {
      return queue.isEmpty();
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(intersect, ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      ChainSyncMessage msg = queue.isEmpty() ? new ChainSyncMessage.Done() : queue.removeFirst();
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      if (!serveBodies) {
        return List.of(); // short fetch ⇒ CANNOT_FETCH (the adopt-stuck signature)
      }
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

  /** A BlockFetch body (bare Conway block arm) whose header binds to {@code h}. */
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

  /** A decodable bare Conway header (same shape as the MultiPeerFollowerTest harness). */
  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(prevHash.length == 0 ? new byte[] {(byte) 0xf6} : new CborWriter().writeBytes(prevHash).toByteArray())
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
