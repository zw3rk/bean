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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Inbound DoS hardening for the Node-to-Node {@link RelayServer}: a per-source connection cap (no
 * single IP may monopolise the inbound surface) and a handshake read timeout (a peer that connects
 * but is slow/silent to complete the version handshake is dropped — slow-loris).
 */
final class RelayHardeningTest {

  private static final long MAGIC = 42L;

  /** A dormant chain reader — these tests never complete a handshake, so it is never queried. */
  private enum StubReader implements ChainReader {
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

  @Test
  void perIpCapBlocksAFloodFromOneSourceButNotOthers() throws IOException {
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      InetAddress a = InetAddress.getByName("10.0.0.1");
      InetAddress b = InetAddress.getByName("10.0.0.2");

      for (int i = 0; i < RelayServer.MAX_CONNECTIONS_PER_IP; i++) {
        assertTrue(relay.tryAcquireIp(a), "slot " + i + " from one IP must be granted");
      }
      assertFalse(relay.tryAcquireIp(a), "one IP cannot exceed its per-source cap");
      // A different source is independent of A's exhausted budget.
      assertTrue(relay.tryAcquireIp(b), "a different IP must still be admitted");
      // Releasing a slot frees room for that source again.
      relay.releaseIp(a);
      assertTrue(relay.tryAcquireIp(a), "a released slot is reusable");
    }
  }

  @Test
  void perIpCapGroupsIpv6ByTheSlash64Prefix() throws IOException {
    // HS-3: an attacker routinely gets a whole /64. The per-IP cap must group IPv6 by the /64
    // routing prefix, not the exact address, or they could open MAX_CONNECTIONS_PER_IP per address.
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      InetAddress a = InetAddress.getByName("2001:db8::1");
      InetAddress sameSixtyFour = InetAddress.getByName("2001:db8::dead:beef"); // same /64 as a
      InetAddress otherSixtyFour = InetAddress.getByName("2001:db8:0:1::1"); // a different /64

      for (int i = 0; i < RelayServer.MAX_CONNECTIONS_PER_IP; i++) {
        assertTrue(relay.tryAcquireIp(a), "slot " + i + " from the /64 must be granted");
      }
      assertFalse(
          relay.tryAcquireIp(sameSixtyFour),
          "a different address in the same /64 shares the exhausted budget");
      assertTrue(relay.tryAcquireIp(otherSixtyFour), "a different /64 is independent");
    }
  }

  @Test
  @Timeout(15)
  void handshakeTimeoutDropsASilentPeer() throws IOException {
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      relay.handshakeTimeoutMillis(300); // shorten for the test
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5000);
        // Send nothing (no handshake). The server must time out its handshake read and close us,
        // so our blocking read returns EOF (-1) rather than parking the relay's ingress thread.
        int eof = socket.getInputStream().read();
        assertEquals(-1, eof, "a silent peer must be dropped (EOF) after the handshake timeout");
      }
    }
  }

  /**
   * HS-2: a peer that completes the handshake then goes wholly silent must be reaped within the
   * steady-state read timeout — not held until OS keepalive (~2 h). Previously {@code
   * setSoTimeout(0)} after the handshake meant such a peer pinned its slot forever; without the fix
   * this test hangs (the relay never closes us) until the {@code @Timeout} fires.
   */
  @Test
  @Timeout(15)
  void steadyStateTimeoutDropsASilentPostHandshakePeer() throws IOException {
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      relay.steadyStateReadTimeoutMillis(300); // shorten for the test
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        // Complete the handshake, then send NOTHING further.
        HandshakeResult hs =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
        assertInstanceOf(HandshakeResult.Accepted.class, hs);
        // One KeepAlive exchange first, so the relay completes its in-flight (handshake-timeout)
        // read and its NEXT read is governed by the steady-state timeout — then we go silent. A
        // compliant peer keeps sending these; here we stop, so the relay must reap us within the
        // steady-state window. (Without HS-2 the post-handshake timeout was infinite and this
        // hangs.)
        assertEquals(7, new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)).probe(7));
        // The relay closing us makes our mux ingress die and close every channel, so a blocking
        // receive on any responder channel unblocks with a closed-channel MuxException.
        MuxChannel chainSync = mux.channel(MiniProtocolId.CHAIN_SYNC);
        assertThrows(MuxException.class, () -> chainSync.receive(r -> r.readUInt()));
      }
    }
  }

  /**
   * F1 + MUX-W2: a malformed / out-of-protocol message from an untrusted peer must end the
   * responder cleanly and tear the WHOLE connection down — not leave a silent half-dead connection.
   * Here a structurally-valid CBOR message with an unknown ChainSync tag (99) makes the relay's
   * chain-sync responder raise a ProtocolException; F1 catches it and returns, MUX-W2 closes the
   * mux, so every other channel on the connection closes too.
   */
  @Test
  @Timeout(15)
  void malformedRequestFromPeerTearsDownTheWholeConnection() throws IOException {
    try (RelayServer relay = new RelayServer(0, MAGIC, StubReader.INSTANCE)) {
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
        // A one-element CBOR array holding the uint 99 — well-formed CBOR, but 99 is not a valid
        // ChainSync message tag, so decodeRequest raises a ProtocolException on the relay.
        mux.channel(MiniProtocolId.CHAIN_SYNC).send(new byte[] {(byte) 0x81, (byte) 0x18, 0x63});
        // The connection must collapse as a unit: a blocking receive on a DIFFERENT protocol
        // unblocks with a closed-channel MuxException. Without F1+MUX-W2 the chain-sync thread dies
        // silently and the other protocols keep serving (the receive would hang until @Timeout).
        MuxChannel blockFetch = mux.channel(MiniProtocolId.BLOCK_FETCH);
        assertThrows(MuxException.class, () -> blockFetch.receive(r -> r.readUInt()));
      }
    }
  }
}
