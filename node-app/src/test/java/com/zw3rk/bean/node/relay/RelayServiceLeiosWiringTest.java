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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Task #26 (Change 1, {@code lode/plan/relay-leios-notify-fetch-serving.md}): the composed light
 * relay ({@link RelayService} — the public magic-164 fan-out) must wire an <b>empty</b> {@link
 * com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore} onto its fan-out {@link
 * RelayServer}, so a v16 peer's LeiosNotify(18)/LeiosFetch(19) get a protocol-legal held-open
 * responder instead of an un-serviced protocol.
 *
 * <p>A blocking, no-data hold is <b>wire-indistinguishable</b> from no responder at all (the spec's
 * own residual-uncertainty finding — {@code waitForever} sanctions silence either way), so the
 * decisive assertion here is direct: {@link RelayServer#leiosRelayConfigured()} on the relay's own
 * fan-out server. That is <b>red before</b> Change 1 (the light relay builds its {@code
 * RelayServer} with no store) and <b>green after</b> (the store is chained on unconditionally, for
 * every net). The rest of the test proves the resulting behavior end-to-end through the real
 * production wiring — not a hand-built {@code RelayServer} — mirroring {@link
 * RelayServiceTest#aDownstreamPeerSyncsTheChainFromTheRelay}.
 */
final class RelayServiceLeiosWiringTest {

  private static final long MAGIC = 164; // Leios testnet magic — the light relay's fan-out port

  private static void await(BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  @Test
  @Timeout(30)
  void theLightRelayServesAnEmptyLeiosLayerAlongsideChainSync(@TempDir Path dir) throws Exception {
    int kBlocks = 4;
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(kBlocks);
    RelayChainFixtures.seed(upstreamDb, chain);
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      RelayService.Config cfg =
          new RelayService.Config(
              MAGIC, "localhost", upstream.port(), 0, 1000, 1000, 0, 100, "mem", null);
      try (RelayService relay = new RelayService(cfg)) {
        relay.start();
        await(() -> relay.window().headerCount() == kBlocks, 20_000);

        // The decisive assertion for Change 1: the light relay's OWN fan-out RelayServer must be
        // wired with a Leios store (empty is fine — the light relay follows no EB layer), not left
        // null. Red before Change 1; green after.
        assertTrue(
            relay.relayServer().leiosRelayConfigured(),
            "the light relay must wire an (empty) Leios store onto its fan-out RelayServer"
                + " (task #26 Change 1)");

        // Behavioral proof through the REAL production wiring: a v16 peer dials the relay's public
        // fan-out (not a hand-built RelayServer) and gets a protocol-legal held-open Notify — never
        // a reply, never a teardown — while ChainSync keeps making progress on the same bearer.
        Mux peer = Mux.connectTcp("localhost", relay.listenPort(), 5_000);
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(peer.channel(MiniProtocolId.HANDSHAKE), MAGIC));

        ChainSyncClient chainSync = new ChainSyncClient(peer.channel(MiniProtocolId.CHAIN_SYNC));
        assertInstanceOf(
            ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
        assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
        ChainSyncMessage.RollForward first =
            assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
        assertArrayEquals(chain.get(0).ns8Header(), first.header(), "first header from the relay");

        MuxChannel notify = peer.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        long timeoutNanos = Duration.ofMillis(400).toNanos();
        MuxException timedOut =
            assertThrows(
                MuxException.class,
                () -> notify.receiveItem(timeoutNanos),
                "the relay's empty store must never reply to RequestNext");
        assertTrue(
            timedOut.getMessage().contains("timed out"),
            "a bounded wait must time out (still open), not observe a closed channel: "
                + timedOut.getMessage());

        // ChainSync still makes progress after the open Leios hold — it did not starve diffusion.
        for (int i = 1; i < kBlocks; i++) {
          ChainSyncMessage.RollForward forward =
              assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
          assertArrayEquals(
              chain.get(i).ns8Header(), forward.header(), "header " + i + " after the Leios hold");
        }

        peer.close();
      }
    }
    upstreamDb.close();
  }
}
