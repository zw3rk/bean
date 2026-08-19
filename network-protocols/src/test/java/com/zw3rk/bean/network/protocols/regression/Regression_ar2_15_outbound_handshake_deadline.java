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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * BEAN-AR2-20260818-15 — <b>the OUTBOUND handshake needs the same total deadline the inbound leg
 * got in BEAN-AR-20260818-03</b>.
 *
 * <p>{@code HandshakeClient.negotiate} sent our {@code MsgProposeVersions} and then did an
 * <em>untimed</em> {@code channel.receive}. {@code MuxChannel.receive(decoder)} parks on {@code
 * awaitUninterruptibly}, so nothing — not a socket read timeout, not a thread interrupt — ends that
 * wait short of the peer closing the connection. The dial set is remote-influenceable (IOG
 * bootstraps, on-chain relay registrations, PeerSharing gossip), and several dial paths are
 * single-threaded, so one unresponsive candidate parks the whole path indefinitely.
 *
 * <p><b>Which state owes the message.</b> Once we have sent the proposal, the peer holds agency in
 * {@code StConfirm} and owes exactly one reply — {@code MsgAcceptVersion}, {@code MsgRefuse} or
 * {@code MsgQueryReply}. Upstream ouroboros-network bounds that state at {@code shortWait} (10 s) in
 * {@code timeLimitsHandshake}; the default here is 60 s, six times that, matching {@code
 * HandshakeServer.DEFAULT_PROPOSAL_TIMEOUT_NANOS} on the mirror leg. This is <em>not</em> the
 * open-ended class of wait (a blocking TxSubmission2 request, a ChainSync {@code MustReply} at the
 * tip): there is no protocol state in which an honest peer legitimately holds the handshake reply.
 *
 * <p>The honest-peer case below is the guard on that: a peer that answers slowly, and in as many
 * pieces as it likes, must still complete the handshake.
 */
final class Regression_ar2_15_outbound_handshake_deadline {

  private static final long MS = 1_000_000L;
  private static final long MAGIC = 2L; // Preview

  private final List<Mux> muxes = new ArrayList<>();

  @AfterEach
  void tearDown() {
    for (Mux mux : muxes) {
      mux.close();
    }
  }

  // -- the bound --------------------------------------------------------------------------------

  @Test
  @Timeout(60)
  void aPeerThatAcceptsOurProposalAndNeverAnswersDoesNotParkTheDialForever() throws Exception {
    Pair link = loopback();
    AtomicReference<Throwable> outcome = new AtomicReference<>();
    Thread dial = negotiateOn(link.client, 500 * MS, outcome);

    // The peer reads our proposal and then simply holds agency — the shape a dead-but-connected
    // relay presents. Nothing further is ever sent.
    assertNotNull(link.server.receiveItem(), "fixture: the peer did receive our proposal");

    dial.join(30_000);
    assertFalse(dial.isAlive(), "an outbound handshake must not park on a silent peer forever");
    assertInstanceOf(
        MuxException.class,
        outcome.get(),
        "…and it ends with the mux's named receive-timeout, not by chance");
  }

  @Test
  @Timeout(60)
  void aPeerThatDribblesAResponseForeverIsBoundedByTheTotalDeadline() throws Exception {
    // The client-side mirror of the -03 slow loris: every byte arrives promptly, so no per-read
    // timeout can ever fire; only a TOTAL deadline ends it. The peer opens a definite-length 4096
    // byte string — a well-formed CBOR prefix that stays incomplete for as long as it likes, and
    // stays under the handshake channel's reassembly cap so no framing violation ends it either.
    Pair link = loopback();
    AtomicReference<Throwable> outcome = new AtomicReference<>();
    Thread dial = negotiateOn(link.client, 500 * MS, outcome);
    assertNotNull(link.server.receiveItem(), "fixture: the peer did receive our proposal");

    Thread dribble =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    link.server.send(new byte[] {0x59, 0x10, 0x00}); // bytes(4096), 0 delivered
                    for (int i = 0; i < 400; i++) {
                      link.server.send(new byte[] {0x00});
                      Thread.sleep(25);
                    }
                  } catch (RuntimeException | InterruptedException ended) {
                    // the dial gave up and the test closed the bearer
                  }
                });
    try {
      dial.join(30_000);
      assertFalse(dial.isAlive(), "a dribbling peer must be bounded by the total deadline");
      assertInstanceOf(MuxException.class, outcome.get());
    } finally {
      dribble.interrupt();
      dribble.join(5_000);
    }
  }

  // -- the guard: an honest peer that is merely slow --------------------------------------------

  @Test
  @Timeout(60)
  void anHonestPeerThatRepliesSlowlyAndInPiecesStillCompletesTheHandshake() throws Exception {
    // The failure mode a deadline can CAUSE is worse and far more common than the one it fixes:
    // dropping healthy peers. This runs the PRODUCTION default (no explicit budget) against a peer
    // that takes its time and delivers the reply one byte per SDU — many partial deliveries, one
    // absolute deadline — and requires the handshake to succeed.
    Pair link = loopback();
    AtomicReference<HandshakeResult> result = new AtomicReference<>();
    Thread dial =
        Thread.ofVirtual()
            .start(
                () ->
                    result.set(
                        HandshakeClient.negotiate(link.client, MAGIC))); // production default budget

    assertNotNull(link.server.receiveItem(), "fixture: the peer received our proposal");
    Thread.sleep(400); // an unhurried peer

    byte[] accept =
        Handshake.acceptVersion(
            HandshakeClient.MAX_VERSION, new VersionData(MAGIC, false, 0, false));
    for (byte b : accept) {
      link.server.send(new byte[] {b});
      Thread.sleep(15);
    }

    dial.join(30_000);
    assertFalse(dial.isAlive(), "the honest handshake completed");
    HandshakeResult.Accepted accepted =
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            result.get(),
            "a slow, piecewise but honest peer must NOT be disconnected by the new deadline");
    assertTrue(accepted.version() >= Handshake.MIN_VERSION);
  }

  // -- harness ----------------------------------------------------------------------------------

  private record Pair(MuxChannel client, MuxChannel server) {}

  private Pair loopback() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    muxes.add(clientMux);
    muxes.add(serverMux);
    return new Pair(
        clientMux.channel(MiniProtocolId.HANDSHAKE),
        serverMux.responderChannel(MiniProtocolId.HANDSHAKE));
  }

  private static Thread negotiateOn(
      MuxChannel channel, long responseTimeoutNanos, AtomicReference<Throwable> outcome) {
    return Thread.ofVirtual()
        .start(
            () -> {
              try {
                HandshakeClient.negotiate(
                    channel,
                    MAGIC,
                    Handshake.MIN_VERSION,
                    HandshakeClient.MAX_VERSION,
                    true,
                    Handshake.PEER_SHARING_DISABLED,
                    responseTimeoutNanos);
              } catch (Throwable failed) {
                outcome.set(failed);
              }
            });
  }
}
