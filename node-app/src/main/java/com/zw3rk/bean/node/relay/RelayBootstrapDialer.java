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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;

/**
 * Outbound peering for the light relay (#89): the relay DIALS a set of well-connected public
 * BOOTSTRAP peers and, over each connection, serves bean's chain + KeepAlive + the <b>PeerSharing
 * responder</b> (advertising the relay's <em>reachable public</em> address). This puts an otherwise
 * serve-only + swarm relay INTO the network's PeerSharing gossip graph, so real pools discover the
 * relay's address, DIAL it, and pull bean's forged blocks — the diffusion an only-ever-dialled
 * relay could never achieve (chicken-and-egg: nobody dials it, so nobody learns its address).
 *
 * <p><b>Why this differs from the producer's outbound-serve</b> (which gets 0 pulls): a peer pulls
 * a chain only over a connection <em>it</em> dialled. The producer advertises an un-dialable NAT
 * address, so its advertised address is useless. The relay advertises a REACHABLE public address —
 * once gossiped, peers can and do dial it, and those inbound dials are what pull bean's chain (the
 * inbound {@link RelayServer} already serves them). This dialer's job is to seed that gossip.
 *
 * <p><b>Serve-only.</b> These connections NEVER write bean's window (it is filled by the producer):
 * {@link N2nResponders} is the responder half only, and we run no follow/initiator ChainSync here.
 * The handshake declares InitiatorAndResponder ({@code initiatorOnly=false}, so a bootstrap peer
 * MAY pull our chain over the same TCP connection) + PeerSharing willingness 1. A KeepAlive client
 * probe loop holds the connection so a healthy idle peer is not reaped; on any drop we reconnect
 * after a gentle backoff (mirrors {@link RelaySwarm}, but a bootstrap set is small + external, so
 * slower).
 *
 * <p><b>Efficacy is empirical.</b> Whether gossip actually yields inbound dials is emergent
 * ouroboros-network behaviour — validate live via the fly external-peer count (#88) and the Δ&gt;5
 * propagation-loss watcher; do not assume. See {@code lode/plan/relay-outbound-peering.md}.
 */
public final class RelayBootstrapDialer implements AutoCloseable {

  private static final int CONNECT_TIMEOUT_MILLIS = 10_000;
  private static final int READ_TIMEOUT_MILLIS =
      135_000; // steady-state; a wholly-silent peer reaped
  private static final long RECONNECT_BACKOFF_MILLIS =
      15_000; // gentle — external peers, not siblings
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 30_000;
  private static final int KEEP_ALIVE_COOKIE = 0x4250; // "BP" — a bootstrap-peer discriminator

  /**
   * A parsed {@code host:port} bootstrap target (host may be a DNS name, resolved at dial time).
   */
  public record Peer(String host, int port) {}

  private final List<Peer> bootstrap;
  private final long networkMagic;
  private final WindowedChainReader window;
  private final IntFunction<List<PeerAddress>> advertise; // the PeerSharing responder's answer
  private final BooleanSupplier running;

  public RelayBootstrapDialer(
      List<Peer> bootstrap,
      long networkMagic,
      WindowedChainReader window,
      IntFunction<List<PeerAddress>> advertise,
      BooleanSupplier running) {
    this.bootstrap = List.copyOf(bootstrap);
    this.networkMagic = networkMagic;
    this.window = window;
    this.advertise = advertise;
    this.running = running;
  }

  /**
   * Parse a {@code host1:port1|host2:port2|…} spec into peers (last-colon split; blanks skipped).
   */
  public static List<Peer> parse(String spec) {
    List<Peer> peers = new ArrayList<>();
    if (spec == null || spec.isBlank()) {
      return peers;
    }
    for (String part : spec.split("[|,]")) {
      String p = part.strip();
      if (p.isEmpty()) {
        continue;
      }
      int colon = p.lastIndexOf(':');
      if (colon <= 0 || colon == p.length() - 1) {
        throw new IllegalArgumentException("malformed bootstrap peer (want host:port): " + p);
      }
      peers.add(new Peer(p.substring(0, colon), Integer.parseInt(p.substring(colon + 1))));
    }
    return peers;
  }

  /** Start one reconnecting dial loop per bootstrap peer, each on its own virtual thread. */
  public void start() {
    for (Peer peer : bootstrap) {
      Thread.ofVirtual()
          .name("relay-bootstrap-" + peer.host() + ":" + peer.port())
          .start(() -> dialLoop(peer));
    }
  }

  private void dialLoop(Peer peer) {
    System.out.printf("🌐 relay bootstrap: dialling %s:%d …%n", peer.host(), peer.port());
    while (running.getAsBoolean()) {
      try {
        serveOnce(peer);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      } catch (RuntimeException dropped) {
        // connection dropped / refused / read timeout — log the reason (was silent) then backoff.
        System.out.printf(
            "🌐 relay bootstrap: %s:%d dial failed (%s) — retry in %ds%n",
            peer.host(), peer.port(), dropped, RECONNECT_BACKOFF_MILLIS / 1000);
      }
      if (!running.getAsBoolean()) {
        return;
      }
      sleep(RECONNECT_BACKOFF_MILLIS);
    }
  }

  /** Dial, handshake, serve the responder bundle + PeerSharing, and hold with KeepAlive probes. */
  private void serveOnce(Peer peer) throws InterruptedException {
    Mux mux = Mux.connectTcp(peer.host(), peer.port(), CONNECT_TIMEOUT_MILLIS, READ_TIMEOUT_MILLIS);
    try {
      HandshakeResult handshake =
          HandshakeClient.negotiate(
              mux.channel(MiniProtocolId.HANDSHAKE),
              networkMagic,
              /* initiatorOnly= */ false,
              /* peerSharing= */ 1);
      if (!(handshake instanceof HandshakeResult.Accepted accepted)) {
        System.out.printf(
            "🌐 relay bootstrap: %s:%d handshake refused (%s)%n",
            peer.host(), peer.port(), handshake);
        return; // refused (wrong magic/version) — backoff + retry
      }
      mux.peerLabel("bootstrap-out:" + peer.host() + ":" + peer.port());
      System.out.printf(
          "🌐 relay bootstrap: peered with %s:%d (v%d) — serving chain + PeerSharing%n",
          peer.host(), peer.port(), accepted.version());
      // Serve-only responder bundle (ChainSync/BlockFetch/KeepAlive server/Tx); NEVER writes
      // window.
      N2nResponders.start(mux, window, null);
      // Serve the PeerSharing responder so this peer learns our REACHABLE advertised address and
      // gossips it — the whole point of dialling out. Runs until the mux closes.
      if (advertise != null) {
        Thread.ofVirtual()
            .name("bootstrap-ps-" + peer.host())
            .start(
                new PeerSharingServer(mux.responderChannel(MiniProtocolId.PEER_SHARING), advertise)
                    ::run);
      }
      // Hold the connection: client KeepAlive probes (the peer's own probes are answered by the
      // KeepAliveServer inside N2nResponders). probe() throws when the connection drops →
      // reconnect.
      KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
      int cookie = KEEP_ALIVE_COOKIE;
      while (running.getAsBoolean()) {
        keepAlive.probe(cookie);
        cookie = (cookie + 1) & 0xFFFF;
        Thread.sleep(KEEP_ALIVE_INTERVAL_MILLIS);
      }
    } finally {
      mux.close();
    }
  }

  @Override
  public void close() {
    // running goes false in the owner (RelayService); the dial loops then drain on their next
    // probe/backoff and close their muxes. Nothing owned at this level.
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }
}
