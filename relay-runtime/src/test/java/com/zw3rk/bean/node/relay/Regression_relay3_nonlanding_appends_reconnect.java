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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.follow.FollowBlock;
import com.zw3rk.bean.node.follow.FollowPolicy;
import com.zw3rk.bean.node.follow.FollowSink;
import com.zw3rk.bean.node.follow.N2nFollowEngine;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (review RELAY-3 — a follow session whose appends stop linking silently
 * fetches-and-drops forever): {@code if (sink.addBlock(block)) added++;} ignored a false return, so
 * a session whose cursor fell BESIDE the shared window tip kept consuming RollForwards,
 * BlockFetched every body, and dropped them ALL — {@code received} advancing as if healthy — while
 * holding the single upstream-admission permit that locks the producer's re-dials out.
 *
 * <p>The fix counts CONSECUTIVE non-landing appends and RETURNS once a full batch's worth ({@link
 * N2nFollowEngine#MAX_CONSECUTIVE_NON_LANDING}) never lands, so the caller's shell reconnects with
 * a fresh intersect. This drives the real {@link N2nFollowEngine#run} against a real {@link
 * RelayServer} producer with a sink that NEVER lands an append (a beside-window zombie).
 */
final class Regression_relay3_nonlanding_appends_reconnect {

  private static final long MAGIC = 2L; // Preview

  private static ChainDb.Block stored(Blk b) {
    return new ChainDb.Block(
        b.blockNo(), b.slot(), b.headerHash(), b.prevHash(), b.ns8Header(), b.body());
  }

  /**
   * A from-genesis producer holding {@code chain} in a large window (answers an ORIGIN intersect).
   */
  private static WindowedChainReader producerHolding(List<Blk> chain) {
    WindowedChainReader w = new WindowedChainReader(10_000, 10_000);
    for (Blk b : chain) {
      assertTrue(w.addBlock(stored(b)), "seed producer block " + b.blockNo());
    }
    return w;
  }

  /**
   * A sink that NEVER lands an append (every addBlock/addHeader/reanchorAhead returns false), but
   * counts the attempts — the beside-window zombie whose {@code received} would look healthy while
   * nothing is stored. Positioning rolls succeed (they are no-ops on an empty window).
   */
  private static final class NeverLandsSink implements FollowSink {
    final AtomicInteger appendAttempts = new AtomicInteger();

    @Override
    public boolean addBlock(FollowBlock block) {
      appendAttempts.incrementAndGet();
      return false;
    }

    @Override
    public boolean addHeader(long b, long s, byte[] h, byte[] p, byte[] hdr) {
      appendAttempts.incrementAndGet();
      return false;
    }

    @Override
    public boolean reanchorAhead(long b, long s, byte[] h, byte[] p, byte[] hdr) {
      appendAttempts.incrementAndGet();
      return false;
    }

    @Override
    public boolean rollbackTo(Point point) {
      return true; // positioning on an empty window is a harmless no-op
    }

    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public int headerCount() {
      return 0;
    }

    @Override
    public List<Point> recentCheckpoints(int max) {
      return List.of(); // empty window ⇒ the engine offers ORIGIN, which the producer accepts
    }
  }

  @Test
  @Timeout(60)
  void aBesideWindowSessionReturnsAfterAFullBatchNeverLandsRatherThanDroppingForever()
      throws Exception {
    // 40 blocks so a whole FETCH_BATCH_BLOCKS (32) batch forms during catch-up before the tip.
    List<Blk> producerChain = RelayChainFixtures.chain(40); // 0..39
    WindowedChainReader producer = producerHolding(producerChain);
    assertTrue(producer.holdsGenesis(), "the producer serves from genesis");

    NeverLandsSink zombie = new NeverLandsSink();
    AtomicBoolean running = new AtomicBoolean(true);

    try (RelayServer up = new RelayServer(0, MAGIC, producer)) {
      up.start();
      Thread follow =
          Thread.ofVirtual()
              .name("relay3-zombie-follow")
              .start(
                  () -> {
                    try (Mux mux = Mux.connectTcp("localhost", up.port(), 5_000)) {
                      if (!(HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC)
                          instanceof HandshakeResult.Accepted)) {
                        return;
                      }
                      // ingress policy: sole upstream, every body fetched — the leios egress shape.
                      N2nFollowEngine.run(
                          new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC)),
                          new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH)),
                          zombie,
                          FollowPolicy.ingress(),
                          running::get);
                    } catch (RuntimeException ended) {
                      // engine returned / connection dropped — expected
                    }
                  });

      // GATE: the follow must RETURN (release the admission permit) rather than fetch-and-drop
      // forever. Before the fix it consumed the whole chain (all dropped) and parked at the tip in
      // receiveNext forever, so this join timed out with the thread still alive.
      follow.join(30_000);
      assertFalse(
          follow.isAlive(),
          "the beside-window session must return after MAX_CONSECUTIVE_NON_LANDING, not park"
              + " forever");
      assertTrue(
          zombie.appendAttempts.get() >= N2nFollowEngine.MAX_CONSECUTIVE_NON_LANDING,
          "it fetched a full batch and dropped it before bailing (attempts="
              + zombie.appendAttempts.get()
              + ")");
    } finally {
      running.set(false);
    }
  }
}
