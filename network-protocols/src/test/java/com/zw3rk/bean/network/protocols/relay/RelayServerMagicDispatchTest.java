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

import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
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
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Plan B step B3: {@link RelayServer#addNetwork} (DARK — not wired into any production path) lets
 * one listener answer more than one network magic on the SAME port, dispatched by the peer's
 * proposal rather than by which port they dialed. bean already refuses a foreign magic with {@code
 * MsgRefuse(VersionMismatch)}; this is tolerance, not a misrouting fix — a peer that lands on the
 * "wrong" port is served if this listener owns that magic, and a peer naming neither the primary
 * nor a bound secondary is refused exactly as a single-network listener refuses today.
 */
final class RelayServerMagicDispatchTest {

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
        // merge(A2.2 x B2): the binding now carries the tx-ingest REGISTRY, not a bare
        // onDead Runnable, so a served responder registers its session where the owner's
        // metrics scrape reads. A private instance keeps this test isolated from shared().
        new TxIngestActivity(System::nanoTime),
        null,
        null,
        Integer.MAX_VALUE); // B4's serving budget is out of scope for these dispatch-only tests
  }

  /**
   * Hand-encode {@code MsgProposeVersions} with the N2N-11 {@code query} flag set — no production
   * client ever sends this (bean never probes), so there is no existing helper; {@link
   * Handshake#writeVersionData} is the one piece of the encoder public enough to reuse directly.
   */
  private static byte[] queryProposal(long magic, int minVersion, int maxVersion) {
    VersionData self = new VersionData(magic, true, Handshake.PEER_SHARING_DISABLED, true);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0); // MsgProposeVersions tag, per Handshake's class javadoc
    w.writeMapHeader(maxVersion - minVersion + 1);
    for (int v = minVersion; v <= maxVersion; v++) {
      w.writeUInt(v);
      Handshake.writeVersionData(w, v, self);
    }
    return w.toByteArray();
  }

  private static long tipBlockNoOf(ChainSyncMessage reply) {
    return switch (reply) {
      case ChainSyncMessage.IntersectFound f -> f.tip().blockNo();
      case ChainSyncMessage.IntersectNotFound n -> n.tip().blockNo();
      default -> throw new AssertionError("unexpected chain-sync reply " + reply);
    };
  }

  @Test
  @Timeout(15)
  void peerOnTheWrongPortIsServedWhenWeOwnItsMagic() throws Exception {
    long primaryMagic = 2L; // Preview
    long secondaryMagic = 164L; // e.g. a Leios testnet magic, added dark via addNetwork
    try (RelayServer relay = new RelayServer(0, primaryMagic, tipReader(111))) {
      relay.addNetwork(binding(secondaryMagic, tipReader(222)));
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        HandshakeResult hs =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), secondaryMagic);
        HandshakeResult.Accepted accepted = assertInstanceOf(HandshakeResult.Accepted.class, hs);
        assertEquals(secondaryMagic, accepted.data().networkMagic());

        ChainSyncMessage reply =
            new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC))
                .findIntersect(List.of(Point.ORIGIN));
        assertEquals(
            222,
            tipBlockNoOf(reply),
            "served from the SECONDARY binding's own reader, not the primary's");
      }
    }
  }

  @Test
  @Timeout(15)
  void foreignMagicIsRefusedIdenticallyToToday() throws Exception {
    long primaryMagic = 2L;
    long secondaryMagic = 164L;
    try (RelayServer relay = new RelayServer(0, primaryMagic, tipReader(111))) {
      relay.addNetwork(binding(secondaryMagic, tipReader(222)));
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        // 42 names neither the primary (2) nor the bound secondary (164): refused exactly as a
        // single-network listener refuses a mismatched magic today.
        HandshakeResult hs = HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), 42L);
        assertInstanceOf(HandshakeResult.Refused.class, hs);
      }
    }
  }

  @Test
  @Timeout(15)
  void singleBindingBehaviourUnchanged() throws Exception {
    long magic = 2L;
    try (RelayServer relay = new RelayServer(0, magic, tipReader(111))) {
      // No addNetwork call: dispatch must fall through to exactly the single-binding path.
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        HandshakeResult hs = HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), magic);
        assertInstanceOf(HandshakeResult.Accepted.class, hs);
      }
    }
  }

  @Test
  @Timeout(15)
  void queryProbeOnSecondaryMagicGetsThatMagicsTable() throws Exception {
    long primaryMagic = 2L;
    long secondaryMagic = 164L;
    try (RelayServer relay = new RelayServer(0, primaryMagic, tipReader(111))) {
      relay.addNetwork(binding(secondaryMagic, tipReader(222)));
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        MuxChannel handshakeChannel = mux.channel(MiniProtocolId.HANDSHAKE);
        handshakeChannel.send(
            queryProposal(secondaryMagic, Handshake.MIN_VERSION, HandshakeClient.MAX_VERSION));
        // Handshake.decodeResponse discards MsgQueryReply's table entirely (it only reports that a
        // query happened), so read the magic out of the raw reply ourselves: [3, {version =>
        // [networkMagic, ...]}] — the FIRST field of the first row's versionData.
        long repliedMagic =
            handshakeChannel.receive(
                r -> {
                  r.readArrayHeader(); // [tag, table]
                  long tag = r.readUInt();
                  if (tag != 3) {
                    throw new AssertionError("expected MsgQueryReply (3), got " + tag);
                  }
                  r.readMapHeader();
                  r.readUInt(); // the lowest offered version key
                  r.readArrayHeader(); // that version's versionData arity
                  return r.readUInt(); // networkMagic — versionData's first field
                },
                5_000_000_000L);
        assertEquals(
            secondaryMagic,
            repliedMagic,
            "a query probe naming an owned secondary magic must get THAT network's table");
      }
    }
  }
}
