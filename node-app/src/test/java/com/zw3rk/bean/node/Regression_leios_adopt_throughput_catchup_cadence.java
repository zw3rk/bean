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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Piece D (lode/plan/leios-adopt-throughput-under-load.md §"no inter-tick idle sleep while actively
 * catching up", acceptance predicate 5): the real selection ticker ({@link
 * MultiPeerFollower#startSelectionTicker}) must skip its unconditional 200&nbsp;ms idle gap while
 * actively catching up a multi-chunk backlog, and revert to the normal cadence once at the tip or
 * on a fetch/verify failure.
 *
 * <p><b>Ground truth.</b> A candidate fragment can hold far more headers than a single {@code
 * selectAndMaybeSwitch} call can ADOPT: the forward catch-up chunk is bounded to ≈16 blocks when
 * headers under-declare their body size ({@code block_body_size = 0}, the real Leios shape — RCA
 * §1.3), regardless of how many validated headers the fragment already holds. This test drives the
 * REAL follow path ({@code runPeer}) to build a fragment 3 chunks ahead of our tip (48 headers)
 * while body fetches fail (CANNOT_FETCH — the fragment still grows via {@code extend()}, but our
 * tip never advances), then flips fetches to succeed and starts the REAL ticker. Because the peer's
 * OWN periodic flush (every 64 headers / on {@code AwaitReply}) never fires again once its pending
 * counter is drained to zero, catching up the 48-block backlog is driven <em>exclusively</em> by
 * the ticker's own {@code selectAndMaybeSwitch} calls — isolating its cadence.
 */
final class Regression_leios_adopt_throughput_catchup_cadence {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});
  private static final long SELECTION_TICK_MILLIS = 200; // MultiPeerFollower.SELECTION_TICK_MILLIS

  // ── header/body construction (Leios shape: block_body_size = 0, the RCA §1.3 under-declare) ──

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(
          com.zw3rk.bean.crypto.Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return com.zw3rk.bean.crypto.Blake2b.hash256(concat);
  }

  /**
   * A bare Conway {@code header_body ‖ kes_sig} array whose {@code block_body_size} field is
   * <b>0</b> — the real Leios ranking-block shape (RCA §1.3: RB txs live in Endorser Blocks, so the
   * declared size under-counts), which is what makes {@link ChainDbReorgExecutor}'s nominal-byte
   * charge bound the forward catch-up chunk to ≈16 blocks regardless of the count cap (512).
   */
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
        .writeUInt(0) // block_body_size = 0 (under-declared, the Leios RB shape)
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

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash))
        .toByteArray();
  }

  private static byte[] hashOf(byte[] ns8) {
    return BlockHeader.decode(ns8).headerHash();
  }

  /** A BlockFetch body (bare Conway block arm) whose header binds to {@code h}. */
  private static byte[] bodyFor(BlockHeader h) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(h.rawHeader())
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  // ── harness (mirrors Regression_adopt_stuck_watchdog) ──────────────────────────────────────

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
            (raw, nonce, sigma, lead, vrfHash) -> true, // crypto stubbed — only structural chaining matters
            2160);
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static MultiPeerFollower follower(ChainDb db, MultiPeerFollower.PeerSession peer) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        address -> peer,
        Point.ORIGIN,
        0L,
        MultiPeerConfig.builder().activeSlotsPerSecond(0.05).build());
  }

  /**
   * Streams {@code n} headers, then a single {@code AwaitReply} (the flush trigger), then parks on
   * {@code AwaitReply} forever (never {@code Done()} — so the session/candidate fragment is NEVER
   * torn down by {@code runPeer}'s reconnect teardown, which would discard the backlog we built).
   * {@code fetchRange} fails (empty ⇒ CANNOT_FETCH) while {@code bodiesAvailable} is false, and
   * serves real matching bodies once flipped true.
   */
  private static final class ThrottledBacklogPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final ArrayDeque<byte[]> headerQueue;
    private final List<byte[]> streamed = new ArrayList<>();
    final AtomicBoolean bodiesAvailable = new AtomicBoolean(false);
    private volatile boolean sentTrailingAwaitReply;
    private volatile boolean stopped;

    ThrottledBacklogPeer(Point intersect, List<byte[]> headers) {
      this.intersect = intersect;
      this.headerQueue = new ArrayDeque<>(headers);
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(intersect, ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      if (!headerQueue.isEmpty()) {
        byte[] h = headerQueue.removeFirst();
        streamed.add(h);
        return new ChainSyncMessage.RollForward(h, ANY_TIP);
      }
      // Every header has been streamed: keep returning AwaitReply forever (never Done()), so the
      // session/fragment stay alive and no further flush is triggered by THIS peer thread once its
      // pending counter drains to zero (state.pending resets to 0 on every flush, and BATCH_HEADERS
      // only increments on a NEW RollForward) — isolating the ticker as the sole adopter.
      if (sentTrailingAwaitReply) {
        parkAtTheTip();
      }
      sentTrailingAwaitReply = true;
      return new ChainSyncMessage.AwaitReply();
    }

    /**
     * A real peer at its tip BLOCKS until it has a new header; this scripted one must not answer
     * the next {@code AwaitReply} instantly instead. {@code requestNext} loops over AwaitReply on the
     * peer's virtual thread without ever returning to {@code runPeer}'s {@code running} check, so an
     * instant reply is a CPU spin that never yields its carrier and outlives the test: two such
     * leaked spinners filled the whole carrier pool of a 2-vCPU CI runner (pool size = CPU count),
     * starving every later virtual thread in the JVM and hanging {@code :node-app:test}. Pause like
     * a quiet peer, and end the session (a disconnect, which {@code runPeer} answers by returning
     * once {@code running} is false) when the test is done.
     */
    private void parkAtTheTip() {
      if (stopped) {
        throw new IllegalStateException("scripted peer stopped by the test");
      }
      try {
        Thread.sleep(10);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IllegalStateException("scripted peer interrupted", e);
      }
    }

    /** End the parked session: the next scripted reply is a disconnect. */
    void stop() {
      stopped = true;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      if (!bodiesAvailable.get()) {
        return List.of(); // short fetch ⇒ CANNOT_FETCH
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

    boolean hasSentTrailingAwaitReply() {
      return sentTrailingAwaitReply;
    }
  }

  private static List<byte[]> chain(int fromN, int toN, byte[] genesisPrev) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = genesisPrev;
    for (int n = fromN; n <= toN; n++) {
      byte[] h = hdr(n, 100L * n, prev);
      out.add(h);
      prev = hashOf(h);
    }
    return out;
  }

  private static void busyWaitUntil(java.util.function.BooleanSupplier condition, long timeoutMs)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMs + "ms");
      }
      Thread.sleep(5);
    }
  }

  // ─────────────────────────────────────────────────────────────────────────── the tests

  /**
   * POSITIVE: 3 chunks (48 headers ÷ ≈16/chunk) of already-validated backlog, adopted by the ticker
   * ALONE. Pre-fix (the unconditional 200 ms sleep) the ticker sleeps while the tip is still behind
   * block 48. Post-fix it re-ticks immediately while progress and backlog remain, so that sleeper
   * is not called until the tip is 48. Wall-clock catch-up time is not the assertion: the chunk
   * work itself can exceed one sleep interval on a loaded machine.
   */
  @Test
  @Timeout(30)
  void tickerSkipsTheIdleSleepWhileBacklogRemains(@TempDir java.nio.file.Path dir)
      throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    List<byte[]> headers = chain(1, 48, new byte[0]);

    ThrottledBacklogPeer peer = new ThrottledBacklogPeer(Point.ORIGIN, headers);
    MultiPeerFollower follower = follower(db, peer);
    AtomicBoolean peerRunning = new AtomicBoolean(true);
    Thread peerThread = Thread.ofVirtual().start(() -> follower.runPeer("peer", peerRunning::get));

    // Build the backlog: the peer streams + a CANNOT_FETCH flush publishes bestCandidateBlockNo,
    // but our tip never advances (bodies unavailable).
    busyWaitUntil(() -> follower.bestCandidateBlockNo() == 48, 5_000);
    busyWaitUntil(peer::hasSentTrailingAwaitReply, 5_000);
    assertTrue(db.tip().isEmpty(), "no adoption happened yet — bodies were unavailable");

    // Recovery: bodies now fetchable. From here, ONLY the ticker (never the peer thread — its
    // pending counter is drained, see ThrottledBacklogPeer's doc) drives adoption.
    peer.bodiesAvailable.set(true);

    // Count an idle sleep whose tip is not yet the backlog tip. The sleeper still sleeps, so the
    // at-tip cadence check below stays a real 200 ms gap. With the fast path off this count is 2
    // (red: logs/ws36-cadence-red.log).
    AtomicInteger sleepsWhileBacklog = new AtomicInteger();
    follower.useSelectionIdleSleep(
        millis -> {
          long tipBlock = db.tip().map(t -> t.blockNo()).orElse(-1L);
          if (tipBlock != 48L) {
            sleepsWhileBacklog.incrementAndGet();
          }
          Thread.sleep(millis);
        });

    AtomicBoolean tickerRunning = new AtomicBoolean(true);
    Thread ticker = follower.startSelectionTicker(tickerRunning::get);
    try {
      busyWaitUntil(() -> db.tip().map(t -> t.blockNo() == 48).orElse(false), 5_000);

      // THE KEY ASSERTION: 3 chunks need 2 inter-chunk gaps. Skipping them means the idle sleeper
      // is not entered while the tip is still behind block 48. Pre-fix those two sleeps fire.
      assertTrue(
          sleepsWhileBacklog.get() == 0,
          "the ticker slept while the 3-chunk backlog remained ("
              + sleepsWhileBacklog.get()
              + " idle sleeps before tip block 48)");

      // REVERT TO NORMAL CADENCE AT THE TIP: once caught up, further ticks make no progress (KEPT
      // — nothing more to adopt), so the ticker must fall back to the full idle sleep. Over one
      // more SELECTION_TICK_MILLIS-scaled window, at most a couple more ticks should have run.
      long ticksAtTip = follower.selectionTickCount();
      Thread.sleep(3 * SELECTION_TICK_MILLIS);
      long ticksAfterWaiting = follower.selectionTickCount();
      assertTrue(
          ticksAfterWaiting - ticksAtTip <= 6,
          "at the tip the ticker reverts to the normal cadence, not a tight loop (ran "
              + (ticksAfterWaiting - ticksAtTip)
              + " ticks over ~3 sleep intervals)");
    } finally {
      tickerRunning.set(false);
      ticker.join(5_000);
      peerRunning.set(false);
      peer.stop();
      peerThread.join(5_000);
      db.close();
    }
  }

  /**
   * NEGATIVE (no busy-spin): bodies stay unavailable forever, so every tick is a fetch/verify
   * failure (CANNOT_FETCH) — the tip never advances despite a peer meaningfully ahead. The ticker
   * must keep paying its normal idle sleep every tick, never hammering {@code selectAndMaybeSwitch}
   * in a tight loop.
   */
  @Test
  @Timeout(30)
  void tickerNeverBusySpinsOnAPersistentFetchFailure(@TempDir java.nio.file.Path dir)
      throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    List<byte[]> headers = chain(1, 20, new byte[0]);

    ThrottledBacklogPeer peer = new ThrottledBacklogPeer(Point.ORIGIN, headers);
    // bodiesAvailable stays false for the entire test — every fetch fails.
    MultiPeerFollower follower = follower(db, peer);
    AtomicBoolean peerRunning = new AtomicBoolean(true);
    Thread peerThread = Thread.ofVirtual().start(() -> follower.runPeer("peer", peerRunning::get));

    busyWaitUntil(() -> follower.bestCandidateBlockNo() == 20, 5_000);
    busyWaitUntil(peer::hasSentTrailingAwaitReply, 5_000);

    AtomicBoolean tickerRunning = new AtomicBoolean(true);
    long ticksBefore = follower.selectionTickCount();
    Thread ticker = follower.startSelectionTicker(tickerRunning::get);
    try {
      long windowMillis = 3 * SELECTION_TICK_MILLIS + 100; // ~3 ticks' worth, generous
      Thread.sleep(windowMillis);
      long ticksAfter = follower.selectionTickCount();

      assertTrue(db.tip().isEmpty(), "no fetch ever succeeded — the tip never advanced");
      // A busy-spin would run thousands of ticks in this window; respecting the cadence runs
      // roughly windowMillis / SELECTION_TICK_MILLIS (~3-4). Generous bound to absorb CI jitter.
      long ranTicks = ticksAfter - ticksBefore;
      assertTrue(
          ranTicks <= 8,
          "CANNOT_FETCH never fast-paths — the ticker kept its normal cadence, not a busy-spin ("
              + ranTicks
              + " ticks over ~"
              + windowMillis
              + "ms)");
    } finally {
      tickerRunning.set(false);
      ticker.join(5_000);
      peerRunning.set(false);
      peer.stop();
      peerThread.join(5_000);
      db.close();
    }
  }
}
