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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.NavigableMap;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET8-1: the handshake negotiates the <b>intersection</b> of the two sides' capabilities. The
 * responder used to answer with its own flags verbatim ({@code initiatorOnly=false}, its own {@code
 * peerSharing}), and the initiator used the accepted remote data verbatim — so a one-sided
 * capability (our {@code peerSharing} ask, their {@code initiatorOnly} offer) was adopted
 * unilaterally. Now both sides intersect: {@code initiatorOnly} is set when either side claims it,
 * {@code peerSharing} only when both sides enable it.
 */
final class Regression_net8_1_handshake_negotiated_capabilities {

  private static final long MAGIC = 2; // Preview
  private static final int VERSION = 14;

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

  /** A back-to-back mux pair (as {@code HandshakeServerTest}); returns the SERVER's channel. */
  private MuxChannel serverHandshakeChannel() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    return serverMux.responderChannel(MiniProtocolId.HANDSHAKE);
  }

  private static NavigableMap<Integer, VersionData> offer(boolean initiatorOnly, int peerSharing) {
    NavigableMap<Integer, VersionData> proposal = new TreeMap<>();
    proposal.put(VERSION, new VersionData(MAGIC, initiatorOnly, peerSharing, false));
    return proposal;
  }

  private static VersionData decide(
      MuxChannel channel, NavigableMap<Integer, VersionData> offer, int peerSharing) {
    HandshakeResult result =
        HandshakeServer.decide(
            channel, offer, MAGIC, Handshake.MIN_VERSION, HandshakeClient.MAX_VERSION, peerSharing);
    return assertInstanceOf(HandshakeResult.Accepted.class, result).data();
  }

  /**
   * (−) A peer-only offer must not be echoed as ours, and our peerSharing ask must not survive a
   * peer that declined it. Pre-fix the server answered {@code (false, <local peerSharing>)}
   * unconditionally.
   */
  @Test
  @Timeout(15)
  void theResponderIntersectsInsteadOfEchoing() throws IOException {
    VersionData agreed =
        decide(
            serverHandshakeChannel(),
            offer(true, Handshake.PEER_SHARING_DISABLED),
            Handshake.PEER_SHARING_ENABLED);
    assertTrue(
        agreed.initiatorOnly(),
        "the peer offered initiatorOnly — pre-fix the server cleared it to false");
    assertEquals(
        Handshake.PEER_SHARING_DISABLED,
        agreed.peerSharing(),
        "the peer declined peerSharing — pre-fix the server still enabled it");
  }

  /** (+) Matching capabilities agree on both flags. */
  @Test
  @Timeout(15)
  void matchingCapabilitiesAgree() throws IOException {
    VersionData agreed =
        decide(
            serverHandshakeChannel(),
            offer(false, Handshake.PEER_SHARING_ENABLED),
            Handshake.PEER_SHARING_ENABLED);
    assertEquals(MAGIC, agreed.networkMagic());
    assertTrue(!agreed.initiatorOnly(), "neither side is initiator-only");
    assertEquals(Handshake.PEER_SHARING_ENABLED, agreed.peerSharing());
  }

  /**
   * (−) The initiator side intersects too: a remote accept with {@code initiatorOnly} set
   * constrains us even when we proposed as a full duplex peer, and our peerSharing ask dies when
   * the remote accept declined it.
   */
  @Test
  void theInitiatorIntersectsInsteadOfAdopting() {
    HandshakeResult.Accepted remote =
        new HandshakeResult.Accepted(
            VERSION, new VersionData(MAGIC, true, Handshake.PEER_SHARING_DISABLED, false));
    HandshakeResult result =
        HandshakeClient.combineCapabilities(remote, false, Handshake.PEER_SHARING_ENABLED);
    VersionData agreed = assertInstanceOf(HandshakeResult.Accepted.class, result).data();
    assertTrue(agreed.initiatorOnly(), "either side's initiatorOnly constrains the agreement");
    assertEquals(
        Handshake.PEER_SHARING_DISABLED,
        agreed.peerSharing(),
        "peerSharing needs both sides — the remote accept declined it");
  }

  /** (+) A refusal passes through the intersection untouched. */
  @Test
  void aRefusalPassesThroughUncombined() {
    HandshakeResult refused = new HandshakeResult.Refused("version mismatch");
    assertSame(
        refused,
        HandshakeClient.combineCapabilities(refused, true, Handshake.PEER_SHARING_ENABLED));
  }
}
