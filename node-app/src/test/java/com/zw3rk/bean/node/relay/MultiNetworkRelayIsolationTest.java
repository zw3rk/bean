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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.node.relay.RelayChainFixtures.Blk;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Two-network behavioural tests for {@link MultiNetworkRelay} — one JVM, N {@link RelayService}
 * instances (complements the structural {@link MultiNetworkRelayTest}).
 *
 * <ul>
 *   <li><b>MN3</b>: one shared {@link SwarmPeers} discovery reaches every co-resident network (a
 *       single {@code <app>.internal} AAAA poll for the whole process, not one per network).
 *   <li><b>MN4</b>: preview (magic 2) + preprod (magic 1) run in one process <b>without
 *       cross-contamination</b> — each follows its own producer's distinct {@link
 *       RelayChainFixtures} chain, fills its own window to its own tip, serves <b>its</b> chain
 *       (and only its chain) to downstream peers, and refuses a peer that offers the other
 *       network's magic.
 * </ul>
 *
 * <p>The per-network "producer" replicates the topology-(i) dial-and-serve pattern from {@link
 * RelayUpstreamListenerTest}: it dials the relay's upstream-listen port, handshakes, runs the
 * {@link RelayAuth} responder, and serves its chain via {@link N2nResponders}.
 */
final class MultiNetworkRelayIsolationTest {

  private static final long PREVIEW_MAGIC = 2L;
  private static final long PREPROD_MAGIC = 1L;
  private static final long EXPIRES = 4_102_444_800L;

  private static void await(BooleanSupplier cond, long timeoutMillis) throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!cond.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  /** Deterministic key material (a 32-byte secret filled with {@code b}). */
  private static byte[] keyMaterial(int b) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    Arrays.fill(s, (byte) b);
    return s;
  }

  // ---- MN3: one shared SwarmPeers across every network -----------------------------------------

  /** A pure-swarm config (swarm on; no upstream dialed) on an ephemeral fan-out port. */
  private static RelayService.Config swarmConfig(long magic) {
    return new RelayService.Config(
        magic, "", 0, 0, 1000, 1000, 0, 100, "mem", null, 0, null, true, null, null);
  }

  @Test
  @Timeout(20)
  void oneSwarmPeersIsSharedAcrossEveryNetwork() throws Exception {
    // ONE discovery with an injected resolver (no real DNS / fly env), threaded into both networks.
    SwarmPeers shared =
        new SwarmPeers("relay-app.internal", Set.of(), name -> List.of("fdaa:0:1::2"));
    List<RelayService.Config> cfgs =
        List.of(swarmConfig(PREVIEW_MAGIC), swarmConfig(PREPROD_MAGIC));
    try (MultiNetworkRelay relay = new MultiNetworkRelay(cfgs, shared)) {
      assertEquals(2, relay.networkCount());
      // Two-phase start-what-you-can (#101 A4): services are constructed + started in start(), so
      // the shared-discovery wiring is asserted once the nets are up.
      relay.start();
      assertSame(
          shared,
          relay.services().get(0).swarmPeers().orElseThrow(),
          "preview reuses the shared discovery");
      assertSame(
          shared,
          relay.services().get(1).swarmPeers().orElseThrow(),
          "preprod reuses the SAME shared discovery (one AAAA poll, not N)");
    }
  }

  // ---- MN4: two networks in one process, no cross-contamination ---------------------------------

  /**
   * A topology-(i) config: the producer dials in on {@code upstreamListenPort} (a concrete free
   * port — {@link RelayService} treats {@code 0} as "no upstream listener"), public fan-out on an
   * ephemeral port.
   */
  private static RelayService.Config listenConfig(
      long magic, int upstreamListenPort, String coldVKeyHex) {
    return new RelayService.Config(
        magic,
        "",
        0,
        0,
        1000,
        1000,
        0,
        100,
        "mem",
        null,
        upstreamListenPort,
        coldVKeyHex,
        false,
        null,
        null);
  }

  /** Two distinct free TCP ports (both sockets held open until allocated, then released). */
  private static int[] twoFreePorts() throws Exception {
    try (ServerSocket a = new ServerSocket(0);
        ServerSocket b = new ServerSocket(0)) {
      return new int[] {a.getLocalPort(), b.getLocalPort()};
    }
  }

  /** Dial the relay's upstream port, handshake, run the auth responder, and serve {@code db}. */
  private static Mux dialAndServe(
      int port, long magic, byte[] authSecret, RelayAuthCert cert, ChainDb db) {
    Mux mux = Mux.connectTcp("localhost", port, 5_000, 0, RelayUpstreamListener.UPSTREAM_PROTOCOLS);
    assertInstanceOf(
        HandshakeResult.Accepted.class,
        HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), magic));
    // The relay is the auth initiator; we (the producer) respond on the responder channel.
    Thread.ofVirtual()
        .start(
            () -> {
              try {
                RelayAuth.respond(
                    mux.responderChannel(MiniProtocolId.RELAY_UPSTREAM_AUTH),
                    authSecret,
                    cert,
                    magic);
              } catch (RuntimeException ended) {
                // the relay closed on a failed auth — expected only in negative paths
              }
            });
    // Serve our chain (+ answer KeepAlive) so the relay can follow it.
    N2nResponders.start(mux, new ChainDbChainReader(db), null);
    return mux;
  }

  /** Assert a downstream peer chain-syncs exactly {@code chain} from the relay's public port. */
  private static void assertServesChain(int port, long magic, List<Blk> chain) {
    Mux peer = Mux.connectTcp("localhost", port, 5_000);
    try {
      assertInstanceOf(
          HandshakeResult.Accepted.class,
          HandshakeClient.negotiate(peer.channel(MiniProtocolId.HANDSHAKE), magic));
      ChainSyncClient chainSync = new ChainSyncClient(peer.channel(MiniProtocolId.CHAIN_SYNC));
      assertInstanceOf(
          ChainSyncMessage.IntersectFound.class, chainSync.findIntersect(List.of(Point.ORIGIN)));
      assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
      for (Blk b : chain) {
        ChainSyncMessage.RollForward forward =
            assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
        assertArrayEquals(
            b.ns8Header(),
            forward.header(),
            "magic " + magic + ": header " + b.blockNo() + " served from the relay");
      }
    } finally {
      peer.close();
    }
  }

  /** True iff a peer is accepted handshaking {@code port} with {@code magic} (else refused). */
  private static boolean handshakeAccepted(int port, long magic) {
    try (Mux peer = Mux.connectTcp("localhost", port, 5_000)) {
      return HandshakeClient.negotiate(peer.channel(MiniProtocolId.HANDSHAKE), magic)
          instanceof HandshakeResult.Accepted;
    } catch (RuntimeException refusedOrDropped) {
      return false;
    }
  }

  @Test
  @Timeout(60)
  void twoNetworksRunInOneProcessWithoutCrossContamination(@TempDir Path dir) throws Exception {
    // Distinct producer cold keys: each relay accepts only ITS network's producer.
    byte[] previewCold = keyMaterial(0x11);
    byte[] previewAuth = keyMaterial(0x12);
    byte[] preprodCold = keyMaterial(0x21);
    byte[] preprodAuth = keyMaterial(0x22);
    RelayAuthCert previewCert =
        RelayAuthCert.issue(
            previewCold, Ed25519.derivePublicKey(previewAuth), 0, PREVIEW_MAGIC, EXPIRES);
    RelayAuthCert preprodCert =
        RelayAuthCert.issue(
            preprodCold, Ed25519.derivePublicKey(preprodAuth), 0, PREPROD_MAGIC, EXPIRES);

    // Two byte-DISTINCT genesis-rooted chains (different lengths AND slot ranges) — a swap between
    // the networks would be unmistakable.
    int previewLen = 6;
    int preprodLen = 4;
    List<Blk> previewChain = RelayChainFixtures.chainFrom(0, previewLen, new byte[0], 100);
    List<Blk> preprodChain = RelayChainFixtures.chainFrom(0, preprodLen, new byte[0], 5_000);
    assertFalse(
        Arrays.equals(previewChain.get(0).ns8Header(), preprodChain.get(0).ns8Header()),
        "the two networks' chains are byte-distinct from block 0");

    ChainDb previewDb = new ChainDb(new ImmutableDb(dir.resolve("preview-up")), 2160);
    ChainDb preprodDb = new ChainDb(new ImmutableDb(dir.resolve("preprod-up")), 2160);
    RelayChainFixtures.seed(previewDb, previewChain);
    RelayChainFixtures.seed(preprodDb, preprodChain);

    int[] upPorts = twoFreePorts(); // distinct upstream-listen ports (RelayService rejects 0 here)
    List<RelayService.Config> cfgs =
        List.of(
            listenConfig(
                PREVIEW_MAGIC,
                upPorts[0],
                HexFormat.of().formatHex(Ed25519.derivePublicKey(previewCold))),
            listenConfig(
                PREPROD_MAGIC,
                upPorts[1],
                HexFormat.of().formatHex(Ed25519.derivePublicKey(preprodCold))));

    try (MultiNetworkRelay relay = new MultiNetworkRelay(cfgs)) {
      relay.start();
      RelayService preview = relay.services().get(0);
      RelayService preprod = relay.services().get(1);

      // Each network's producer dials its OWN relay and serves its OWN chain.
      Mux previewProducer =
          dialAndServe(
              preview.upstreamListenPort(), PREVIEW_MAGIC, previewAuth, previewCert, previewDb);
      Mux preprodProducer =
          dialAndServe(
              preprod.upstreamListenPort(), PREPROD_MAGIC, preprodAuth, preprodCert, preprodDb);

      // Both windows fill to their OWN tip — independently.
      await(() -> preview.window().headerCount() == previewLen, 30_000);
      await(() -> preprod.window().headerCount() == preprodLen, 30_000);
      assertEquals(previewLen - 1, preview.window().tip().blockNo(), "preview followed its chain");
      assertEquals(preprodLen - 1, preprod.window().tip().blockNo(), "preprod followed its chain");

      // Each relay SERVES exactly its own chain to a downstream peer (the fan-out side). A
      // cross-contaminated window would fail these per-block header assertions.
      assertServesChain(preview.listenPort(), PREVIEW_MAGIC, previewChain);
      assertServesChain(preprod.listenPort(), PREPROD_MAGIC, preprodChain);

      // Network isolation at the handshake: each relay refuses the OTHER network's magic.
      assertTrue(
          handshakeAccepted(preview.listenPort(), PREVIEW_MAGIC), "preview accepts its own magic");
      assertFalse(
          handshakeAccepted(preview.listenPort(), PREPROD_MAGIC),
          "preview refuses a peer offering preprod's magic");
      assertFalse(
          handshakeAccepted(preprod.listenPort(), PREVIEW_MAGIC),
          "preprod refuses a peer offering preview's magic");

      previewProducer.close();
      preprodProducer.close();
    }
    previewDb.close();
    preprodDb.close();
  }
}
