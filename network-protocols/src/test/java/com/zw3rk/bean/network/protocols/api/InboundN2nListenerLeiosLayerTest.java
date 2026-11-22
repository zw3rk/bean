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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.net.Socket;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * PLAN-RELAY-leios-carriage.md §7, A7 series: {@link
 * InboundN2nListener.Settings#leiosVoteSource()} lets a caller (the fly relay's {@code
 * LeiosVoteBuffer}, adapted to raw bytes at ITS OWN boundary) supply votes to serve on the fan-out
 * without any demo-wire type crossing this owner-neutral facade — and, when none is supplied,
 * preserves the pre-existing {@code experimentalLeiosHold} empty-hold behaviour a different
 * module's test of the same wiring ({@code RelayServiceLeiosWiringTest}) and {@code
 * RelayLeiosEmptyStoreTcpTest} already pin.
 */
final class InboundN2nListenerLeiosLayerTest {

  private static InboundN2nListener.ChainView emptyChain() {
    return new InboundN2nListener.ChainView() {
      @Override
      public N2nResponderSession.Tip tip() {
        return new N2nResponderSession.Tip(N2nResponderSession.Point.origin(), -1);
      }

      @Override
      public Optional<N2nResponderSession.Point> findIntersect(
          List<N2nResponderSession.Point> points) {
        return Optional.of(N2nResponderSession.Point.origin());
      }

      @Override
      public Optional<N2nResponderSession.Header> nextHeader(N2nResponderSession.Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(N2nResponderSession.Point point) {
        return Optional.empty();
      }
    };
  }

  /**
   * A minimal fixed {@link InboundN2nListener.LeiosVoteSource} that yields exactly one canned
   * {@code Votes} message (raw wire bytes — this facade only ever sees bytes), then parks — the
   * shape a caller's real adapter (bean-ops's {@code LeiosVoteBuffer}) would present.
   */
  private static final class FixedVoteSource implements InboundN2nListener.LeiosVoteSource {
    private final byte[] rawVotesMessage;

    FixedVoteSource(DemoLeiosNotify.Vote vote) {
      this.rawVotesMessage = new DemoLeiosNotify.Votes(List.of(vote)).encode();
    }

    @Override
    public RawSource newSubscription() {
      AtomicBoolean served = new AtomicBoolean(false);
      Object park = new Object();
      return () -> {
        if (served.compareAndSet(false, true)) {
          return rawVotesMessage;
        }
        synchronized (park) {
          park.wait();
        }
        throw new IllegalStateException("unreachable");
      };
    }
  }

  @Test
  @Timeout(20)
  void aSuppliedLeiosLayerIsServedToInboundPeers() throws Exception {
    DemoLeiosNotify.Vote vote = new DemoLeiosNotify.Vote(new byte[32], 7, flaggedSig());
    FixedVoteSource source = new FixedVoteSource(vote);
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(
                0, 2, 1, false, false, false, true, 32, false, List.of(), false,
                Optional.empty(), Optional.of(source))
            // Loopback ephemeral bind: no other process can take this port number (L3).
            .withBindAddress(java.net.InetAddress.getLoopbackAddress());

    try (N2nResponderSession listener = InboundN2nListener.open(settings, emptyChain())) {
      listener.start();
      try (Socket socket =
          new Socket(java.net.InetAddress.getLoopbackAddress(), listener.port())) {
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        try {
          mux.start();
          assertInstanceOf(
              HandshakeResult.Accepted.class,
              HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), 2));
          var notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
          notify.send(new DemoLeiosNotify.RequestNext().encode());
          DemoLeiosNotify reply = DemoLeiosNotify.decode(notify.receiveItem());
          assertInstanceOf(DemoLeiosNotify.Votes.class, reply);
          assertTrue(((DemoLeiosNotify.Votes) reply).votes().contains(vote));
        } finally {
          mux.close();
        }
      }
    }
  }

  @Test
  @Timeout(20)
  void noSuppliedLayerKeepsTheEmptyProtocolLegalHold() throws Exception {
    // The pre-A7 12-arg constructor: leiosLayer defaults to Optional.empty(), experimentalLeiosHold
    // true — exactly today's RelayServiceLeiosWiringTest / RelayLeiosEmptyStoreTcpTest contract.
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(
                0, 2, 1, false, false, false, true, 32, false, List.of(), true, Optional.empty())
            .withBindAddress(java.net.InetAddress.getLoopbackAddress()); // L3: loopback ephemeral

    try (N2nResponderSession listener = InboundN2nListener.open(settings, emptyChain())) {
      listener.start();
      try (Socket socket =
          new Socket(java.net.InetAddress.getLoopbackAddress(), listener.port())) {
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        try {
          mux.start();
          assertInstanceOf(
              HandshakeResult.Accepted.class,
              HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), 2));
          var notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
          notify.send(new DemoLeiosNotify.RequestNext().encode());
          MuxException timedOut =
              assertThrows(
                  MuxException.class,
                  () -> notify.receiveItem(Duration.ofMillis(400).toNanos()),
                  "no layer supplied ⇒ the empty hold never replies");
          assertTrue(timedOut.getMessage().contains("timed out"), timedOut.getMessage());
        } finally {
          mux.close();
        }
      }
    }
  }

  /** A 48-byte vote signature carrying the compressed-G1 flag, which the vote decoder requires. */
  private static byte[] flaggedSig() {
    byte[] sig = new byte[48];
    sig[0] = (byte) 0x80;
    return sig;
  }
}
