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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Task #26 — the light relay ({@link RelayService}, wired via {@link RelayServer#leiosRelay}) must
 * service <b>LeiosNotify (mux 18)</b> / <b>LeiosFetch (mux 19)</b> for a v16 peer even though it
 * follows no EB layer (an <b>empty</b> {@link LeiosRelayStore}), instead of leaving them unserved —
 * the gap that got a real Musashi node demoted ({@code
 * lode/plan/relay-leios-notify-fetch-serving.md}).
 *
 * <p>Per the spec's option (c) legality proof (upstream {@code LeiosDemoOnlyTestNotify}: {@code
 * timeLimitsLeiosNotify = waitForever}, the server holds {@code ServerAgency} in {@code StBusy} and
 * replies only when it has something): an empty-store relay that <b>holds {@code RequestNext} open
 * indefinitely, replying with nothing,</b> is the protocol-legal steady state — not a hang, not a
 * teardown. This test proves exactly that shape end-to-end over a real TCP connection, and that it
 * does not starve concurrent ChainSync progress on the same bearer.
 */
final class RelayLeiosEmptyStoreTcpTest {

  private static final long MAGIC = 164; // Leios testnet magic

  private static byte[] hash(int i) {
    byte[] h = new byte[32];
    h[31] = (byte) i;
    return h;
  }

  private static byte[] header(int i) {
    return new CborWriter().writeBytes(("hdr" + i).getBytes()).toByteArray();
  }

  private static byte[] body(int i) {
    return new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray();
  }

  @Test
  @Timeout(30)
  void aV16PeerHoldsAnOpenNotifyWhileChainSyncKeepsMakingProgress(@TempDir Path dir)
      throws IOException {
    int n = 6;
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    for (int i = 0; i < n; i++) {
      byte[] prev = i == 0 ? new byte[0] : hash(i - 1);
      chainDb.addBlock(new ChainDb.Block(i, 100L * i, hash(i), prev, header(i), body(i)));
    }

    // Change 1: the relay serves the Leios layer from an EMPTY store — exactly what the light
    // relay / sentry / forge-serve wire in production (they follow no EB layer).
    try (RelayServer relay =
        new RelayServer(0, MAGIC, new ChainDbChainReader(chainDb))
            .leiosRelay(new LeiosRelayStore())) {
      relay.start();

      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();

        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
        assertInstanceOf(HandshakeResult.Accepted.class, handshake);

        // ---- ChainSync pulls the first half of the chain (mux 2) — normal progress. ----
        ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        assertInstanceOf(
            ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
        assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
        for (int i = 0; i < n / 2; i++) {
          ChainSyncMessage.RollForward forward =
              assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
          assertArrayEquals(header(i), forward.header(), "header " + i + " before the Leios hold");
        }

        // ---- LeiosNotify (18): request next — the server has nothing (empty store) and must
        // hold ServerAgency open indefinitely rather than reply or tear the bearer down
        // (waitForever, §3 of the spec). Assert a BOUNDED wait times out (not a Done / closed
        // channel), proving a live-but-blocked hold. ----
        MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        long timeoutNanos = Duration.ofMillis(400).toNanos();
        MuxException timedOut =
            assertThrows(
                MuxException.class,
                () -> notify.receiveItem(timeoutNanos),
                "an empty-store relay must never reply to RequestNext");
        assertTrue(
            timedOut.getMessage().contains("timed out"),
            "the wait must time out (still open) — NOT a closed-channel exception: "
                + timedOut.getMessage());

        // ---- LeiosFetch (19): an unsolicited BlockRequest (no prior offer — the empty store has
        // nothing to offer) must be skipped (the #126 guard) without killing the responder; a
        // BlockTxsRequest legally answers with an empty tx list, proving the responder stayed
        // alive. ----
        MuxChannel fetch = mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
        DemoPoint arbitraryPoint = new DemoPoint(4242, hash(0x7e));
        fetch.send(new DemoLeiosFetch.BlockRequest(arbitraryPoint).encode());
        fetch.send(
            new DemoLeiosFetch.BlockTxsRequest(arbitraryPoint, DemoLeiosFetch.selectFirst(1))
                .encode());
        DemoLeiosFetch.BlockTxs txs =
            assertInstanceOf(
                DemoLeiosFetch.BlockTxs.class, DemoLeiosFetch.decode(fetch.receiveItem()));
        assertEquals(0, txs.txs().size(), "an empty store has no txs to serve");

        // ---- ChainSync still replies AFTER the Leios hold — the open 18/19 channels did not
        // starve block diffusion on the same bearer. ----
        for (int i = n / 2; i < n; i++) {
          ChainSyncMessage.RollForward forward =
              assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
          assertArrayEquals(header(i), forward.header(), "header " + i + " after the Leios hold");
        }

        mux.close();
      }
    } finally {
      chainDb.close();
    }
  }
}
