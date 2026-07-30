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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.net.InetAddress;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * End-to-end tests for {@link RelayService} — the composed light relay. They prove the headline
 * Phase-3 properties of {@code lode/plan/light-relay-build-handoff.md}: a downstream peer
 * chain-syncs + block-fetches the chain <b>from the relay</b> (fan-out: bean uploads once, the
 * relay serves the peer), and an inbound tx submitted to the relay reaches the upstream (bean)
 * byte-exact. The "upstream bean" is a {@link RelayServer} serving a {@link RelayChainFixtures}
 * chain.
 */
final class RelayServiceTest {

  private static final long MAGIC = 2L; // Preview

  private static void await(BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  /**
   * A minimal, decode-valid standalone tx [body, witnesses, is_valid, aux]; body {0:n} varies it.
   */
  private static byte[] tx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /**
   * A TxSubmission2 provider that offers exactly one tx (the downstream peer pushing to the relay).
   */
  private static TxProvider singleTxProvider(byte[] tx) {
    byte[] id = RelayTxForwarder.txIdOf(tx);
    return (fromIndex, max) ->
        fromIndex == 0 && max > 0
            ? List.of(new TxProvider.Entry(id, TxSubmission2.txWireSize(tx.length), tx))
            : List.of();
  }

  /** A TxConsumer that records the txs the upstream (bean) is asked to admit. */
  private static final class RecordingTxConsumer implements TxConsumer {
    final List<byte[]> received = Collections.synchronizedList(new java.util.ArrayList<>());
    final Set<String> ids = ConcurrentHashMap.newKeySet();

    @Override
    public boolean hasTx(byte[] txId) {
      return ids.contains(HexFormat.of().formatHex(txId));
    }

    @Override
    public void receive(byte[] tx) {
      received.add(tx);
      ids.add(HexFormat.of().formatHex(RelayTxForwarder.txIdOf(tx)));
    }
  }

  @Test
  @Timeout(30)
  void aDownstreamPeerSyncsTheChainFromTheRelay(@TempDir Path dir) throws Exception {
    int kBlocks = 6;
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(kBlocks);
    RelayChainFixtures.seed(upstreamDb, chain);
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      RelayService.Config cfg =
          new RelayService.Config(
              MAGIC, "localhost", upstream.port(), 0, 1000, 1000, 0, 100, "mem", null);
      try (RelayService relay = new RelayService(cfg)) {
        relay.start();
        await(() -> relay.window().headerCount() == kBlocks, 20_000);

        // The downstream peer talks to the RELAY's public listener (not bean) and syncs from it.
        Mux peer = Mux.connectTcp("localhost", relay.listenPort(), 5_000);
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(peer.channel(MiniProtocolId.HANDSHAKE), MAGIC));
        await(() -> relay.peerRegistry().snapshot().activeConnections() == 1, 5_000);

        ChainSyncClient chainSync = new ChainSyncClient(peer.channel(MiniProtocolId.CHAIN_SYNC));
        assertInstanceOf(
            ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
        assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
        for (Blk b : chain) {
          ChainSyncMessage.RollForward forward =
              assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
          assertArrayEquals(
              b.ns8Header(), forward.header(), "header " + b.blockNo() + " from relay");
        }

        BlockFetchClient blockFetch =
            new BlockFetchClient(peer.channel(MiniProtocolId.BLOCK_FETCH));
        List<byte[]> blocks =
            blockFetch.fetchRange(chain.get(0).point(), chain.get(kBlocks - 1).point());
        assertEquals(kBlocks, blocks.size(), "the peer fetched the whole chain from the relay");
        for (int i = 0; i < kBlocks; i++) {
          assertArrayEquals(
              new CborWriter().writeCborInCbor(chain.get(i).body()).toByteArray(),
              blocks.get(i),
              "block " + i + " byte-exact from the relay");
        }
        peer.close();
        await(() -> relay.peerRegistry().snapshot().activeConnections() == 0, 5_000);
      }
    }
    upstreamDb.close();
  }

  @Test
  @Timeout(30)
  void aDownstreamPeerSyncsByteExactFromADiskBackedRelay(@TempDir Path dir) throws Exception {
    int kBlocks = 5;
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    List<Blk> chain = RelayChainFixtures.chain(kBlocks);
    RelayChainFixtures.seed(upstreamDb, chain);
    try (RelayServer upstream = new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb))) {
      upstream.start();
      // bodies off-heap on disk — the mainnet / constrained-host configuration.
      RelayService.Config cfg =
          new RelayService.Config(
              MAGIC,
              "localhost",
              upstream.port(),
              0,
              1000,
              1000,
              0,
              100,
              "disk",
              dir.resolve("relay-bodies").toString());
      try (RelayService relay = new RelayService(cfg)) {
        relay.start();
        await(() -> relay.window().headerCount() == kBlocks, 20_000);

        Mux peer = Mux.connectTcp("localhost", relay.listenPort(), 5_000);
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(peer.channel(MiniProtocolId.HANDSHAKE), MAGIC));
        BlockFetchClient blockFetch =
            new BlockFetchClient(peer.channel(MiniProtocolId.BLOCK_FETCH));
        List<byte[]> blocks =
            blockFetch.fetchRange(chain.get(0).point(), chain.get(kBlocks - 1).point());
        assertEquals(kBlocks, blocks.size(), "the peer fetched the whole chain from a disk relay");
        for (int i = 0; i < kBlocks; i++) {
          assertArrayEquals(
              new CborWriter().writeCborInCbor(chain.get(i).body()).toByteArray(),
              blocks.get(i),
              "block " + i + " byte-exact from the disk-backed relay");
        }
        peer.close();
      }
    }
    upstreamDb.close();
  }

  @Test
  @Timeout(30)
  void anInboundTxReachesTheUpstreamThroughTheRelay(@TempDir Path dir) throws Exception {
    ChainDb upstreamDb = new ChainDb(new ImmutableDb(dir.resolve("up")), 2160);
    RelayChainFixtures.seed(upstreamDb, RelayChainFixtures.chain(2));
    RecordingTxConsumer beanMempool = new RecordingTxConsumer();
    try (RelayServer upstream =
        new RelayServer(0, MAGIC, new ChainDbChainReader(upstreamDb), beanMempool)) {
      upstream.start();
      RelayService.Config cfg =
          new RelayService.Config(
              MAGIC, "localhost", upstream.port(), 0, 1000, 1000, 1024, 100, "mem", null);
      try (RelayService relay = new RelayService(cfg)) {
        relay.start();
        await(
            () -> relay.window().headerCount() == 2, 20_000); // the relay is connected + following

        // A downstream peer submits a tx to the RELAY (peer = TxSubmission2 provider).
        byte[] tx = tx(7);
        Mux peer = Mux.connectTcp("localhost", relay.listenPort(), 5_000);
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(peer.channel(MiniProtocolId.HANDSHAKE), MAGIC));
        Thread submit =
            Thread.ofVirtual()
                .start(
                    () -> {
                      try {
                        new TxSubmission2Client(
                                peer.channel(MiniProtocolId.TX_SUBMISSION2), singleTxProvider(tx))
                            .run();
                      } catch (RuntimeException ended) {
                        // connection closed at the end of the test — expected
                      }
                    });

        // The relay buffered it and pushed it up to bean, whose mempool recorded it byte-exact.
        await(() -> !beanMempool.received.isEmpty(), 20_000);
        assertArrayEquals(tx, beanMempool.received.get(0), "the inbound tx reached the upstream");
        peer.close();
        submit.join(2_000);
      }
    }
    upstreamDb.close();
  }

  // ---- MN3: an optional pre-built SwarmPeers shared across the co-resident networks
  // --------------

  /** A pure-swarm config (swarm on, no upstream/listener dialed) on an ephemeral fan-out port. */
  private static RelayService.Config swarmConfig() {
    return new RelayService.Config(
        MAGIC, "", 0, 0, 1000, 1000, 0, 100, "mem", null, 0, null, true, null, null);
  }

  @Test
  @Timeout(20)
  void aProvidedSwarmPeersIsReusedRatherThanRebuilt() throws Exception {
    // One pre-built discovery (injected resolver ⇒ no real DNS / fly env needed).
    SwarmPeers shared =
        new SwarmPeers("relay-app.internal", Set.of(), name -> List.of("fdaa:0:1::2"));
    try (RelayService relay = new RelayService(swarmConfig(), shared)) {
      assertSame(
          shared, relay.swarmPeers().orElseThrow(), "the relay reuses the supplied discovery");
    }
  }

  @Test
  @Timeout(20)
  void theSingleNetworkPathBuildsItsOwnSwarmDiscovery() throws Exception {
    // No shared instance + not a fly env (FLY_APP_NAME unset under test) ⇒ forFlyApp() returns
    // null:
    // the single-network constructor built its OWN discovery (it did not borrow a shared/global
    // one)
    // — fully back-compat.
    try (RelayService relay = new RelayService(swarmConfig())) {
      assertTrue(
          relay.swarmPeers().isEmpty(),
          "off a fly env, the single-network path builds its own (null) discovery");
    }
  }

  @Test
  @Timeout(20)
  void aNonSwarmRelayIgnoresEvenAProvidedDiscovery() throws Exception {
    // swarm=false ⇒ the relay never joins the swarm, even when a shared discovery is supplied.
    RelayService.Config noSwarm =
        new RelayService.Config(
            MAGIC, "", 0, 0, 1000, 1000, 0, 100, "mem", null, 0, null, false, null, null);
    SwarmPeers shared = new SwarmPeers("relay-app.internal", Set.of(), name -> List.of());
    try (RelayService relay = new RelayService(noSwarm, shared)) {
      assertTrue(
          relay.swarmPeers().isEmpty(), "a non-swarm relay ignores even a provided discovery");
    }
  }

  // ---- #98: the PeerSharing responder shares a real peer list, not just itself
  // ------------------

  private static PeerAddress addr(String ip, int port) throws Exception {
    return PeerAddress.of(InetAddress.getByName(ip), port); // a literal — no DNS
  }

  @Test
  void sharePeersReturnsSelfFirstThenKnownPublicPeers() throws Exception {
    PeerAddress self = addr("1.1.1.1", 3001);
    List<PeerAddress> known = List.of(addr("5.6.7.8", 40001), addr("9.10.11.12", 40002));
    List<PeerAddress> shared = RelayService.sharePeers(self, known, 8);
    assertEquals(3, shared.size(), "self + both known public peers");
    assertEquals(self, shared.get(0), "our own advertised address is shared first");
    assertTrue(shared.contains(known.get(0)) && shared.contains(known.get(1)), "and both peers");
  }

  @Test
  void sharePeersRespectsTheCountCap() throws Exception {
    PeerAddress self = addr("1.1.1.1", 3001);
    List<PeerAddress> known =
        List.of(addr("5.6.7.8", 40001), addr("9.10.11.12", 40002), addr("13.14.15.16", 40003));
    // count=2 ⇒ self + exactly one known peer.
    List<PeerAddress> two = RelayService.sharePeers(self, known, 2);
    assertEquals(2, two.size(), "the requested count is a hard cap");
    assertEquals(self, two.get(0), "self still comes first under the cap");
    // count=1 ⇒ just ourselves (self takes the only slot) — the prior behaviour.
    assertEquals(List.of(self), RelayService.sharePeers(self, known, 1), "count=1 ⇒ self only");
  }

  @Test
  void sharePeersReturnsJustSelfWhenNoPeersAreKnown() throws Exception {
    PeerAddress self = addr("1.1.1.1", 3001);
    assertEquals(
        List.of(self),
        RelayService.sharePeers(self, List.of(), 8),
        "with no known peers the responder degrades to just our advertised address");
  }

  @Test
  void sharePeersReturnsEmptyForNonPositiveCount() throws Exception {
    PeerAddress self = addr("1.1.1.1", 3001);
    assertTrue(RelayService.sharePeers(self, List.of(addr("5.6.7.8", 40001)), 0).isEmpty());
    assertTrue(RelayService.sharePeers(self, List.of(addr("5.6.7.8", 40001)), -1).isEmpty());
  }

  @Test
  void sharePeersSharesKnownPeersEvenWhenSelfIsUnresolvable() throws Exception {
    // self == null models an unresolvable advertise host — we still seed the gossip graph.
    List<PeerAddress> known = List.of(addr("5.6.7.8", 40001));
    assertEquals(known, RelayService.sharePeers(null, known, 8), "known peers shared without self");
  }

  @Test
  void sharePeersDeDupesSelfAgainstAKnownPeer() throws Exception {
    PeerAddress self = addr("5.6.7.8", 40001);
    List<PeerAddress> shared = RelayService.sharePeers(self, List.of(self), 8);
    assertEquals(List.of(self), shared, "our own address is not duplicated when also a known peer");
  }

  // ---- #100: prefer the DIALABLE dialled peers over the inbound registry's ephemeral-port peers
  // -

  @Test
  void sharePeersPreferringDialedPutsSelfThenDialedThenRegistry() throws Exception {
    PeerAddress self = addr("1.1.1.1", 3001);
    List<PeerAddress> dialed = List.of(addr("5.6.7.8", 3001), addr("9.10.11.12", 3001));
    List<PeerAddress> registry = List.of(addr("13.14.15.16", 40001)); // ephemeral source port
    List<PeerAddress> shared = RelayService.sharePeersPreferringDialed(self, dialed, registry, 8);
    assertEquals(
        List.of(self, dialed.get(0), dialed.get(1), registry.get(0)),
        shared,
        "self first, then the dialable dialled peers, then the registry fallback fills the count");
  }

  @Test
  void sharePeersPreferringDialedFiltersNonPublicAndDeDupes() throws Exception {
    PeerAddress self = addr("1.1.1.1", 3001);
    // A loopback, an RFC1918 and a fly-6PN fdaa:: dialled peer are all excluded by
    // PublicPeerFilter;
    // a public dialled peer that also appears in the registry is shared exactly once.
    List<PeerAddress> dialed =
        List.of(
            addr("127.0.0.1", 3001), // loopback — excluded
            addr("10.0.0.5", 3001), // RFC1918 private — excluded
            addr("fdaa:0:1::2", 3001), // fly-6PN ULA — excluded
            addr("5.6.7.8", 3001)); // public — kept
    List<PeerAddress> registry = List.of(addr("5.6.7.8", 3001)); // duplicate of the public dialled
    List<PeerAddress> shared = RelayService.sharePeersPreferringDialed(self, dialed, registry, 8);
    assertEquals(
        List.of(self, addr("5.6.7.8", 3001)),
        shared,
        "non-public dialled peers excluded, the public one shared once despite the registry dup");
  }

  @Test
  void sharePeersPreferringDialedRespectsTheCountCap() throws Exception {
    PeerAddress self = addr("1.1.1.1", 3001);
    List<PeerAddress> dialed = List.of(addr("5.6.7.8", 3001), addr("9.10.11.12", 3001));
    List<PeerAddress> registry = List.of(addr("13.14.15.16", 40001));
    // count=2 ⇒ self + exactly one dialled peer; the second dialled peer + the registry are
    // dropped.
    assertEquals(
        List.of(self, addr("5.6.7.8", 3001)),
        RelayService.sharePeersPreferringDialed(self, dialed, registry, 2),
        "self + the highest-priority dialled peer, capped");
    assertTrue(
        RelayService.sharePeersPreferringDialed(self, dialed, registry, 0).isEmpty(),
        "count 0 ⇒ empty");
  }

  @Test
  void sharePeersPreferringDialedDegradesToSelfPlusRegistryWhenNoDialedPeers() throws Exception {
    PeerAddress self = addr("1.1.1.1", 3001);
    List<PeerAddress> registry = List.of(addr("13.14.15.16", 40001));
    assertEquals(
        List.of(self, addr("13.14.15.16", 40001)),
        RelayService.sharePeersPreferringDialed(self, List.of(), registry, 8),
        "no dialled peers ⇒ self + the inbound registry fallback (today's behaviour)");
  }

  @Test
  void sharePeersPreferringDialedSharesDialedEvenWhenSelfIsUnresolvable() throws Exception {
    // self == null models an unresolvable advertise host — the dialled peers still seed the graph.
    List<PeerAddress> dialed = List.of(addr("5.6.7.8", 3001));
    assertEquals(
        dialed,
        RelayService.sharePeersPreferringDialed(null, dialed, List.of(), 8),
        "dialled peers shared without a self address");
  }
}
