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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HS-MAGIC-FALLBACK, end-to-end through {@link RelayServer#serve}: a peer may propose several
 * versions naming DIFFERENT network magics in one {@code MsgProposeVersions} table (a dual-stack-
 * aware dialer trying more than one network at once). Upstream ouroboros-network always decides
 * accept/refuse for the single greatest common version alone (see {@code
 * com.zw3rk.bean.network.protocols.handshake.HandshakeServer}'s class javadoc); bean used to
 * keep scanning down for a lower version whose magic it recognised, unconditionally. That tolerance
 * is now scoped to a GENUINE multi-network listener ({@link RelayServer#addNetwork} was actually
 * called, i.e. {@code bindings} holds more than the primary) — a plain single-network listener
 * (what every production node/producer/relay runs today, since {@code addNetwork} is DARK) must
 * refuse exactly as upstream does.
 */
final class Regression_hs_magic_fallback_relay_scope {

  private static ChainReader tipReader(long blockNo) {
    Tip tip = new Tip(Point.ORIGIN, blockNo);
    return new ChainReader() {
      @Override
      public Tip tip() {
        return tip;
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
    };
  }

  private static NetworkBinding binding(long magic, ChainReader reader) {
    return new NetworkBinding(
        magic,
        reader,
        null,
        (base, peer) -> base,
        peer -> {},
        peer -> {},
        ProtocolViolationLog.NOOP,
        new TxIngestActivity(System::nanoTime),
        null,
        null,
        Integer.MAX_VALUE);
  }

  /**
   * A hand-built {@code MsgProposeVersions} naming {@code topMagic} at {@link
   * HandshakeClient#MAX_VERSION} and {@code lowMagic} at {@link Handshake#MIN_VERSION} — the
   * greatest common version is unambiguously {@code MAX_VERSION}, and its magic is {@code
   * topMagic}. Entries are written in ascending version-key order, as {@code decodeOffers}
   * requires.
   */
  private static byte[] mixedMagicProposal(long topMagic, long lowMagic) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0); // [0, versionTable]: MsgProposeVersions
    w.writeMapHeader(2);
    w.writeUInt(Handshake.MIN_VERSION);
    Handshake.writeVersionData(
        w,
        Handshake.MIN_VERSION,
        new VersionData(lowMagic, false, Handshake.PEER_SHARING_DISABLED, false));
    w.writeUInt(HandshakeClient.MAX_VERSION);
    Handshake.writeVersionData(
        w,
        HandshakeClient.MAX_VERSION,
        new VersionData(topMagic, false, Handshake.PEER_SHARING_DISABLED, false));
    return w.toByteArray();
  }

  private static HandshakeResult negotiateMixedMagicProposal(
      RelayServer relay, long topMagic, long lowMagic) throws Exception {
    try (Socket socket = new Socket()) {
      socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
      Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
      mux.start();
      MuxChannel handshakeChannel = mux.channel(MiniProtocolId.HANDSHAKE);
      handshakeChannel.send(mixedMagicProposal(topMagic, lowMagic));
      return handshakeChannel.receive(Handshake::decodeResponse, 5_000_000_000L);
    }
  }

  /**
   * (-) a PLAIN single-network listener (no {@code addNetwork}: every production relay/node/
   * producer today) must refuse a proposal whose top (greatest common) version names a magic it
   * does not own, even though a lower version names its own — exactly as upstream, never falling
   * back.
   */
  @Test
  @Timeout(15)
  void singleNetworkListenerRefusesOnAMismatchedTopVersionEvenIfALowerVersionMatches()
      throws Exception {
    long primaryMagic = 2L;
    long foreignMagic = 999L;
    try (RelayServer relay = new RelayServer(0, primaryMagic, tipReader(111))) {
      relay.start(); // no addNetwork: single-network listener
      HandshakeResult hs = negotiateMixedMagicProposal(relay, foreignMagic, primaryMagic);
      assertInstanceOf(
          HandshakeResult.Refused.class,
          hs,
          "a single-network listener must decide only the greatest common version (magic "
              + foreignMagic
              + ") and refuse, never fall back to the lower version naming its own magic — got "
              + hs);
    }
  }

  /**
   * (+) a GENUINE multi-network listener ({@code addNetwork} called) keeps today's tolerance: a
   * proposal whose top version names a magic owned by NEITHER network still dispatches to the lower
   * version's magic when that one is a bound secondary.
   */
  @Test
  @Timeout(15)
  void multiNetworkListenerStillDispatchesToALowerVersionNamingABoundSecondary() throws Exception {
    long primaryMagic = 2L;
    long secondaryMagic = 164L;
    long trulyForeignMagic = 999L; // owned by neither the primary nor the bound secondary
    try (RelayServer relay = new RelayServer(0, primaryMagic, tipReader(111))) {
      relay.addNetwork(binding(secondaryMagic, tipReader(222)));
      relay.start();
      HandshakeResult hs = negotiateMixedMagicProposal(relay, trulyForeignMagic, secondaryMagic);
      HandshakeResult.Accepted accepted = assertInstanceOf(HandshakeResult.Accepted.class, hs);
      assertEquals(
          secondaryMagic,
          accepted.data().networkMagic(),
          "dispatches to the bound secondary named at the lower version");
    }
  }
}
