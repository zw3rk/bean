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
package com.zw3rk.bean.network.protocols.handshake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Drives our {@link HandshakeServer} responder with the real {@link HandshakeClient} initiator over
 * two muxes wired back-to-back: a peer negotiates the handshake with us as it would when connecting
 * to a relay.
 */
final class HandshakeServerTest {

  private static final long MAGIC = 2; // Preview

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  private void connect() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
  }

  @Test
  @Timeout(15)
  void acceptsTheHighestCommonVersion() throws IOException, InterruptedException {
    connect();
    AtomicReference<HandshakeResult> serverResult = new AtomicReference<>();
    Thread server =
        Thread.ofVirtual()
            .start(
                () ->
                    serverResult.set(
                        HandshakeServer.respond(
                            serverMux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC)));

    HandshakeResult clientResult =
        HandshakeClient.negotiate(clientMux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
    server.join();

    HandshakeResult.Accepted accepted =
        assertInstanceOf(HandshakeResult.Accepted.class, clientResult);
    assertEquals(HandshakeClient.MAX_VERSION, accepted.version(), "highest common version");
    assertEquals(MAGIC, accepted.data().networkMagic());
    HandshakeResult.Accepted serverAccepted =
        assertInstanceOf(HandshakeResult.Accepted.class, serverResult.get());
    assertEquals(HandshakeClient.MAX_VERSION, serverAccepted.version());
  }

  /**
   * #131: the producer's diffusion-reach path — the server (our inbound RelayServer) advertises
   * {@code PeerSharingEnabled} via {@code respond(.., 1)}, and the duplex client (our outbound
   * {@code tcpFactory}: InitiatorAndResponder + peerSharing) negotiates it via the new {@code
   * negotiate(channel, magic, initiatorOnly, peerSharing)} overload. The client sees the server's
   * {@code peerSharing=1} in the accepted v14 version data.
   */
  @Test
  @Timeout(15)
  void advertisesPeerSharingOnTheDuplexConnection() throws IOException, InterruptedException {
    connect();
    AtomicReference<HandshakeResult> serverResult = new AtomicReference<>();
    Thread server =
        Thread.ofVirtual()
            .start(
                () ->
                    serverResult.set(
                        HandshakeServer.respond(
                            serverMux.responderChannel(MiniProtocolId.HANDSHAKE), MAGIC, 1)));
    HandshakeResult clientResult =
        HandshakeClient.negotiate(clientMux.channel(MiniProtocolId.HANDSHAKE), MAGIC, false, 1);
    server.join();

    HandshakeResult.Accepted accepted =
        assertInstanceOf(HandshakeResult.Accepted.class, clientResult);
    assertEquals(1, accepted.data().peerSharing(), "server advertised PeerSharingEnabled (v14)");
    assertInstanceOf(HandshakeResult.Accepted.class, serverResult.get());
  }

  /**
   * PLAN B / step B1: {@code respond} is a two-line composition of {@code receiveProposal} then
   * {@code decide}. Driving the two phases explicitly — as a future dispatching caller must, to
   * inspect the proposal's magic before deciding which network binding answers it — must still
   * produce the same accept as calling {@code respond} directly.
   */
  @Test
  @Timeout(15)
  void receiveProposalThenDecideComposesToAnAccept() throws IOException, InterruptedException {
    connect();
    AtomicReference<HandshakeResult> serverResult = new AtomicReference<>();
    Thread server =
        Thread.ofVirtual()
            .start(
                () -> {
                  var handshakeChannel = serverMux.responderChannel(MiniProtocolId.HANDSHAKE);
                  var proposal =
                      HandshakeServer.receiveProposal(
                          handshakeChannel, HandshakeServer.DEFAULT_PROPOSAL_TIMEOUT_NANOS);
                  serverResult.set(
                      HandshakeServer.decide(
                          handshakeChannel,
                          proposal,
                          MAGIC,
                          Handshake.MIN_VERSION,
                          HandshakeClient.MAX_VERSION,
                          Handshake.PEER_SHARING_DISABLED));
                });

    HandshakeResult clientResult =
        HandshakeClient.negotiate(clientMux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
    server.join();

    HandshakeResult.Accepted accepted =
        assertInstanceOf(HandshakeResult.Accepted.class, clientResult);
    assertEquals(HandshakeClient.MAX_VERSION, accepted.version(), "highest common version");
    assertEquals(MAGIC, accepted.data().networkMagic());
    assertInstanceOf(HandshakeResult.Accepted.class, serverResult.get());
  }

  @Test
  @Timeout(15)
  void refusesAMismatchedNetworkMagic() throws IOException, InterruptedException {
    connect();
    AtomicReference<HandshakeResult> serverResult = new AtomicReference<>();
    Thread server =
        Thread.ofVirtual()
            .start(
                () ->
                    serverResult.set(
                        HandshakeServer.respond(
                            serverMux.responderChannel(MiniProtocolId.HANDSHAKE), 999)));

    // The client offers Preview magic; the server insists on a different magic.
    HandshakeResult clientResult =
        HandshakeClient.negotiate(clientMux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
    server.join();

    assertInstanceOf(HandshakeResult.Refused.class, clientResult);
    assertInstanceOf(HandshakeResult.Refused.class, serverResult.get());
  }

  /**
   * Diagnostic logging: a magic-mismatch refusal must name what the PEER offered — its version
   * range and network magic — not just the magic we expect. Tunnelled peers all present as {@code
   * 127.0.0.1}, so the offered magic is the only way to identify a mis-dialing peer (e.g. a preprod
   * peer, magic 1, hitting a preview port — the refusal flood we saw live).
   */
  @Test
  @Timeout(15)
  void refusalNamesThePeersOfferedMagicAndVersions() throws IOException, InterruptedException {
    connect();
    AtomicReference<HandshakeResult> serverResult = new AtomicReference<>();
    Thread server =
        Thread.ofVirtual()
            .start(
                () ->
                    serverResult.set(
                        HandshakeServer.respond(
                            serverMux.responderChannel(MiniProtocolId.HANDSHAKE), 999)));

    // Peer offers Preview magic (2); our server insists on 999 → refuse, and the reason must carry
    // BOTH our expected magic (999) and what the peer offered (versions … magic(s) [2]).
    HandshakeClient.negotiate(clientMux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
    server.join();

    HandshakeResult.Refused refused =
        assertInstanceOf(HandshakeResult.Refused.class, serverResult.get());
    String reason = refused.reason();
    assertTrue(reason.contains("network magic 999"), "names the magic we expect: " + reason);
    assertTrue(reason.contains("peer offered"), "names that it is the peer's offer: " + reason);
    assertTrue(reason.contains("magic(s) [2]"), "names the peer's offered magic (2): " + reason);
    assertTrue(reason.contains("versions"), "names the peer's offered version range: " + reason);
  }
}
