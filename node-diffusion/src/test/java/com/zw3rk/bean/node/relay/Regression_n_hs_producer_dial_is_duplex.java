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

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeServer;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N-HS (2026-09-18 review, Medium), producer half: {@link RelayUpstreamClient} proposed {@code
 * initiatorOnly = true} ({@code InitiatorOnlyDiffusionMode}) and then started the responder bundle
 * — ChainSync, BlockFetch, TxSubmission2 and KeepAlive responders — on the same bearer. The
 * producer's chain reaches the relay over exactly those responders, so the connection is duplex and
 * the handshake must say so ({@code InitiatorAndResponderDiffusionMode}), as every other bean dial
 * that serves does (DIFF-1).
 */
final class Regression_n_hs_producer_dial_is_duplex {

  private static final long MAGIC = 164L;
  private static final long EXPIRES = 4_102_444_800L; // 2100-01-01

  private static byte[] seed(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  private final byte[] coldSecret = seed(0x11);
  private final byte[] authSecret = seed(0x22);
  private final RelayAuthCert cert =
      RelayAuthCert.issue(coldSecret, Ed25519.derivePublicKey(authSecret), 0, MAGIC, EXPIRES);

  private ServerSocket relayListener;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private Thread producer;

  @AfterEach
  void tearDown() throws Exception {
    running.set(false);
    if (relayListener != null) {
      relayListener.close();
    }
    if (producer != null) {
      producer.interrupt();
      producer.join(5_000);
    }
  }

  private static final class EmptyChainReader implements ChainReader {
    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.empty();
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  /** (−/+) Every version the producer proposes to its relay declares a duplex connection. */
  @Test
  @Timeout(30)
  void theProducerProposesInitiatorAndResponderToItsRelay() throws Exception {
    relayListener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    RelayUpstreamClient.ServeSpec spec =
        new RelayUpstreamClient.ServeSpec(
            "localhost",
            relayListener.getLocalPort(),
            MAGIC,
            authSecret,
            cert,
            new EmptyChainReader(),
            null,
            running::get,
            50,
            com.zw3rk.bean.node.DiffusionObserver.NOOP,
            null,
            null,
            null);
    producer = Thread.ofVirtual().start(() -> RelayUpstreamClient.serve(spec));

    try (Socket socket = relayListener.accept()) {
      Mux relay =
          new Mux(
              new StreamBearer(socket.getInputStream(), socket.getOutputStream()),
              Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
              Set.of(
                  MiniProtocolId.HANDSHAKE.number(), MiniProtocolId.RELAY_UPSTREAM_AUTH.number()));
      relay.start();
      NavigableMap<Integer, VersionData> proposal =
          HandshakeServer.receiveProposal(
              relay.responderChannel(MiniProtocolId.HANDSHAKE), 10_000_000_000L);
      relay.close();
      assertFalse(proposal.isEmpty(), "the producer must propose at least one version");
      for (var entry : proposal.entrySet()) {
        assertFalse(
            entry.getValue().initiatorOnly(),
            "version "
                + entry.getKey()
                + ": the producer serves its chain on this bearer, so it must not propose"
                + " InitiatorOnlyDiffusionMode");
      }
    }
  }
}
