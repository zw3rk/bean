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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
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
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the <b>partition self-forge watchdog blind spot</b> (observed live TWICE on
 * leios/Musashi, 2026-07): the producer is <em>partitioned</em> — peers connected, keepalives
 * flowing, but ZERO network blocks delivered — yet its own solo forges keep advancing the tip. The
 * live signature: {@code ⛓ followed} lines stop entirely, {@code ⚒️ forged} continues, no STALL
 * escalation; the node soloed a doomed fork ~2,400 blocks behind the real network before a manual
 * restart (an earlier ~12 min episode cost 61 orphans).
 *
 * <p><b>The masking mechanism.</b> Every stall watchdog keys on {@code ChainDb.tipVersion()}
 * ({@code MultiPeerFollower.follow} feeds it to both {@code FollowStallWatchdog}s), and {@code
 * ChainDb.addBlockLocked} bumps {@code tipVersion} for EVERY appended block — including the forge
 * loop's own {@code addBlock}. {@code FollowStallWatchdog.stalled} treats ANY tip change as
 * progress ({@code tipVersion != lastTipVersion → lastProgressMillis = now}), so on a dense net
 * (leios f=0.05, bean holding ~30% election share ⇒ a self-forge every ~60–70 s on average, well
 * inside the 150 s window) the quiet/stall window is reset forever while ZERO network blocks flow.
 * The #177 fast peer-ahead path can't fire either: the candidate fragments froze at the
 * partition-time network height and bean's solo fork grows PAST them, so {@code peerAheadByHeight}
 * is false. The #197 density escalation is never even consulted — it runs only after the (never
 * firing) watchdog fires.
 *
 * <p><b>The fix under test:</b> the follow loop tracks the last NETWORK-delivered adoption
 * separately (a {@code selectAndMaybeSwitch} SWITCHED commit — the only path that adopts
 * peer-fetched blocks; self-forged appends never stamp it) and escalates {@code
 * forceReconnectAll()} when the delivery drought is statistically implausible under the configured
 * #197 density — expected network blocks ≈ activeSlotsPerSecond × drought − ourOwnForgesInDrought
 * (the self-calibrating share estimate), judged by the existing {@code quietWindowImplausible}
 * e⁻⁷ bar. Density unconfigured (0.0, the default) keeps the watch off, mirroring #197's gating.
 */
final class Regression_partition_self_forge_watchdog_blindness {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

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
            (raw, nonce, sigma, lead) -> true,
            2160);
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  /**
   * The live partition shape as a peer: connects, answers findIntersect (so the mux/keepalive layer
   * looks perfectly healthy), then serves NOTHING — {@code requestNext} parks until the session is
   * force-closed (the keepalive-masked silent ChainSync). Only {@link
   * MultiPeerFollower#forceReconnectAll} (via the escalation under test) closes it.
   */
  private static final class SilentPeer implements MultiPeerFollower.PeerSession {
    final CountDownLatch released = new CountDownLatch(1);
    final AtomicInteger closes;

    SilentPeer(AtomicInteger closes) {
      this.closes = closes;
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      // Claim the first offered point (our tip) so the consume loop proceeds to requestNext.
      return new ChainSyncMessage.IntersectFound(points.get(0), ANY_TIP);
    }

    @Override
    public ChainSyncMessage requestNext() {
      try {
        released.await(); // the partition: connected but silent, forever
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      throw new ProtocolException("session closed (silent partition peer)");
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return List.of();
    }

    @Override
    public void close() {
      closes.incrementAndGet();
      released.countDown();
    }
  }

  /**
   * THE BLIND SPOT (red before the fix): peers are connected and healthy at the transport level but
   * deliver ZERO blocks, while our own forges keep advancing the tip. With the #197 density
   * configured, the follow loop MUST escalate a forced reconnect once the delivery drought is
   * implausible — today it never does (the self-forged tipVersion bumps reset every stall window),
   * so the node solos a doomed fork indefinitely.
   *
   * <p>The density is set absurdly high (1000 blocks/s) purely so the implausibility bar (~7
   * expected network blocks) is crossed within one 4 s watchdog tick — the decision math is
   * identical to the live f=0.05 case, just at test speed.
   */
  @Test
  @Timeout(90)
  void partitionedProducerEscalatesDespiteItsOwnForgesAdvancingTheTip(
      @TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    List<byte[]> headers = new ArrayList<>();
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      headers.add(h);
      prev = BlockHeader.decode(h).headerHash();
    }

    AtomicInteger closes = new AtomicInteger();
    List<SilentPeer> peers = java.util.Collections.synchronizedList(new ArrayList<>());
    MultiPeerFollower.PeerSessionFactory factory =
        address -> {
          SilentPeer p = new SilentPeer(closes);
          peers.add(p);
          return p;
        };
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            factory,
            Point.ORIGIN,
            0L,
            // #197-style density gating: the watch is ON because the density is configured.
            MultiPeerConfig.builder().activeSlotsPerSecond(1000.0).build());

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow =
        Thread.ofVirtual()
            .name("partition-follow")
            .start(() -> follower.follow(List.of("silent-peer"), running::get));

    try {
      // Self-forge while the peer stays silent: extend the tip once a second (the mask). The forge
      // loop's ChainDb.addBlock is exactly this append — tipVersion bumps on every one.
      long deadline = System.currentTimeMillis() + 30_000;
      long blockNo = 4;
      long slot = 400;
      while (System.currentTimeMillis() < deadline && closes.get() == 0) {
        byte[] h = hdr(blockNo, slot, prev, 0x40);
        db.addBlock(toBlock(h));
        prev = BlockHeader.decode(h).headerHash();
        blockNo++;
        slot += 100;
        Thread.sleep(1_000);
      }

      assertTrue(
          closes.get() >= 1,
          "PARTITION BLIND SPOT: zero network blocks were delivered for an implausible window"
              + " (density configured) while self-forges advanced the tip — the follow loop must"
              + " escalate forceReconnectAll, but no session was ever force-closed: the self-forged"
              + " tipVersion bumps masked every stall watchdog");
    } finally {
      running.set(false);
      // Unpark every parked requestNext so the peer threads can observe running=false and exit.
      long joinDeadline = System.currentTimeMillis() + 20_000;
      while (follow.isAlive() && System.currentTimeMillis() < joinDeadline) {
        synchronized (peers) {
          for (SilentPeer p : peers) {
            p.released.countDown();
          }
        }
        follow.join(250);
      }
      assertFalse(follow.isAlive(), "the follow loop must shut down cleanly");
      db.close();
    }
  }

  /**
   * NEGATIVE (the healthy case must stay quiet): the same loop, density configured, but the peer
   * DELIVERS a chain we adopt — network deliveries flow, so the partition watch must never fire.
   * Uses the scripted-adoption shape from MultiPeerFollowerTest driven through the full follow
   * loop; the peer session must never be force-closed by a watchdog within the observation window.
   */
  @Test
  @Timeout(90)
  void deliveringPeerIsNeverForceReconnected(@TempDir java.nio.file.Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = BlockHeader.decode(h).headerHash();
    }
    byte[] tip = db.tip().orElseThrow().hash();

    // A peer that serves two fresh blocks (an adoption = a network delivery) then idles parked —
    // exactly a healthy low-traffic net between blocks.
    AtomicInteger closes = new AtomicInteger();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    byte[] h5 = hdr(5, 500, BlockHeader.decode(h4).headerHash(), 0x40);
    final class DeliveringPeer implements MultiPeerFollower.PeerSession {
      final CountDownLatch parked = new CountDownLatch(1);
      private final java.util.Deque<ChainSyncMessage> script =
          new java.util.ArrayDeque<>(
              List.of(
                  new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP),
                  new ChainSyncMessage.RollForward(h4, ANY_TIP),
                  new ChainSyncMessage.RollForward(h5, ANY_TIP),
                  new ChainSyncMessage.AwaitReply()));
      private final List<byte[]> streamed = new ArrayList<>();

      @Override
      public ChainSyncMessage findIntersect(List<Point> points) {
        return new ChainSyncMessage.IntersectFound(Point.at(300, tip), ANY_TIP);
      }

      @Override
      public ChainSyncMessage requestNext() {
        ChainSyncMessage msg = script.pollFirst();
        if (msg == null) {
          try {
            parked.await(); // at tip: a healthy quiet stretch (keepalives fine, nothing new)
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          throw new ProtocolException("session closed (test shutdown)");
        }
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
            out.add(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeUInt(com.zw3rk.bean.network.protocols.blockfetch.BlockView
                        .CONWAY_BLOCK)
                    .writeArrayHeader(5)
                    .writeEncoded(h.rawHeader())
                    .writeArrayHeader(0)
                    .writeArrayHeader(0)
                    .writeMapHeader(0)
                    .writeArrayHeader(0)
                    .toByteArray());
          }
        }
        return out;
      }

      @Override
      public void close() {
        closes.incrementAndGet();
        parked.countDown();
      }
    }

    List<DeliveringPeer> peers = java.util.Collections.synchronizedList(new ArrayList<>());
    MultiPeerFollower follower =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(),
            8,
            address -> {
              DeliveringPeer p = new DeliveringPeer();
              peers.add(p);
              return p;
            },
            Point.ORIGIN,
            0L,
            MultiPeerConfig.builder().activeSlotsPerSecond(1000.0).build());

    AtomicBoolean running = new AtomicBoolean(true);
    Thread follow =
        Thread.ofVirtual()
            .name("healthy-follow")
            .start(() -> follower.follow(List.of("delivering-peer"), running::get));
    try {
      // Observe two full watchdog ticks past the adoption: a delivery-refreshed follow must never
      // be force-reconnected, no matter how high the configured density.
      long deadline = System.currentTimeMillis() + 12_000;
      while (System.currentTimeMillis() < deadline) {
        Thread.sleep(250);
      }
      assertTrue(db.tip().orElseThrow().blockNo() >= 5, "the delivered chain was adopted");
      assertTrue(
          closes.get() == 0,
          "network deliveries flowed (the drought clock was refreshed by the adoption) — the"
              + " partition watch must NOT force-reconnect a healthy peer");
    } finally {
      running.set(false);
      long joinDeadline = System.currentTimeMillis() + 20_000;
      while (follow.isAlive() && System.currentTimeMillis() < joinDeadline) {
        synchronized (peers) {
          for (DeliveringPeer p : peers) {
            p.parked.countDown();
          }
        }
        follow.join(250);
      }
      assertFalse(follow.isAlive(), "the follow loop must shut down cleanly");
      db.close();
    }
  }
}
