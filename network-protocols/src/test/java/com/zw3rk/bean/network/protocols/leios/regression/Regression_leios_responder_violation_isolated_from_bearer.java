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
package com.zw3rk.bean.network.protocols.leios.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.io.IOException;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression: the Leios relay responders (LeiosNotify mux 18 / LeiosFetch mux 19) were started with
 * {@code RelayServer.startResponder}, which per MUX-W2 closes the <b>whole mux</b> on any exit. Their
 * demo codecs refuse ANY unknown key ({@code DemoLeios{Fetch,Notify}.decode} throw {@link
 * IllegalStateException}) and {@code DemoLeiosFetchServer.serve} throws on a server-only message — so
 * ONE malformed Leios message from an untrusted peer collapsed the entire connection, dropping the
 * consensus-critical ChainSync/BlockFetch multiplexed on the same bearer. On a live producer that
 * bearer is the egress path forged blocks travel out on.
 *
 * <p>The Leios layer is best-effort (participation Level 1); TxSubmission2 already avoids exactly
 * this with {@code startNonFatalResponder} — "a bad message … must drop only this mini-protocol,
 * never block diffusion". The fix starts the Leios responders non-fatally and routes the decode
 * violation through the {@link ProtocolViolationLog} (as the essential responders do via {@code
 * Responders.endOnViolation}) so the drop is attributed to the peer instead of a bare unchecked
 * throw on a virtual thread.
 *
 * <p>RED against the pre-fix code: every case here fails at the ChainSync/BlockFetch/KeepAlive
 * round-trip, because the mux is already closed.
 */
final class Regression_leios_responder_violation_isolated_from_bearer {

  private static final long MAGIC = 42L;

  /** A dormant chain reader: the diffusion responders answer, they just have nothing to serve. */
  private enum EmptyReader implements ChainReader {
    INSTANCE;

    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.empty();
    }

    @Override
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  /**
   * Connect to a Leios-serving relay, push {@code malformed} onto mini-protocol {@code protocolId},
   * then prove the diffusion half of the same bearer is still serving.
   */
  private void assertDiffusionSurvives(int protocolId, byte[] malformed, String expectedProtocol)
      throws IOException, InterruptedException {
    List<ProtocolViolation> recorded = new CopyOnWriteArrayList<>();
    ProtocolViolationLog violations = ProtocolViolationLog.counting(recorded::add);

    try (RelayServer relay = LoopbackBind.relay(MAGIC, EmptyReader.INSTANCE)) {
      relay.leiosRelay(new LeiosRelayStore());
      relay.violationLog(violations);
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(LoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));

        // Baseline: block diffusion serves this bearer before the Leios violation.
        assertInstanceOf(
            ChainSyncMessage.IntersectNotFound.class,
            new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC))
                .findIntersect(List.of(Point.ORIGIN)),
            "the bearer serves ChainSync before the malformed Leios message");

        mux.channel(protocolId).send(malformed);
        // Let the relay decode it (and, on the buggy path, close the whole mux).
        Thread.sleep(500);

        // THE property: only the Leios mini-protocol is dropped; diffusion keeps serving.
        assertInstanceOf(
            ChainSyncMessage.IntersectNotFound.class,
            new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC))
                .findIntersect(List.of(Point.ORIGIN)),
            "a malformed Leios message must NOT kill ChainSync on the shared bearer");
        assertEquals(
            List.of(),
            new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH))
                .fetchRange(Point.ORIGIN, Point.ORIGIN),
            "BlockFetch still answers on the shared bearer");
        assertEquals(
            0x51,
            new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)).probe(0x51),
            "KeepAlive still round-trips on the shared bearer");
        assertFalse(mux.isClosed(), "the bearer is still open");

        // The secondary half: the drop is attributed to the peer, not a silent thread death.
        assertTrue(
            recorded.stream()
                .anyMatch(
                    v ->
                        v.detail().contains(expectedProtocol)
                            && v.peer().startsWith("inbound:")),
            "the Leios violation is recorded against the peer: " + recorded);
      }
    }
  }

  /** An unknown LeiosFetch key — {@code DemoLeiosFetch.decode} refuses it. */
  @Test
  @Timeout(60)
  void malformedLeiosFetchMessageDropsOnlyThatMiniProtocol() throws Exception {
    assertDiffusionSurvives(
        DemoLeiosFetch.MINI_PROTOCOL_ID,
        new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray(),
        "leios-fetch");
  }

  /** An unknown LeiosNotify key — {@code DemoLeiosNotify.decode} refuses it. */
  @Test
  @Timeout(60)
  void malformedLeiosNotifyMessageDropsOnlyThatMiniProtocol() throws Exception {
    assertDiffusionSurvives(
        DemoLeiosNotify.MINI_PROTOCOL_ID,
        new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray(),
        "leios-notify");
  }

  /**
   * A well-formed but <b>server-only</b> LeiosFetch message ({@code [1, eb]} — a reply, which only a
   * server sends): {@code DemoLeiosFetchServer.serve}'s default branch throws on it. Same isolation
   * requirement, different throw site.
   */
  @Test
  @Timeout(60)
  void serverOnlyLeiosFetchMessageDropsOnlyThatMiniProtocol() throws Exception {
    byte[] serverOnly =
        new DemoLeiosFetch.Block(List.of(new DemoLeiosFetch.TxRef(new byte[32], 7))).encode();
    assertDiffusionSurvives(DemoLeiosFetch.MINI_PROTOCOL_ID, serverOnly, "leios-fetch");
  }
}
