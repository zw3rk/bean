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
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;
import java.util.function.Predicate;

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
 * <p><b>Consume PeerSharing (#97).</b> Advertising alone makes the relay <em>discoverable</em> but
 * never <em>expands</em> its own view of the graph. So on each connection whose peer advertised
 * PeerSharing willingness, we also run the PeerSharing <b>client</b> (initiator channel) to REQUEST
 * a batch of that peer's peers, then DIAL a bounded, de-duplicated subset of the newly-learned ones
 * — each getting the identical serve-only + advertise + KeepAlive treatment as a bootstrap peer
 * (they reuse the same reconnecting {@link #dialLoop}). This is what turns a passive advertiser
 * into an active participant in the gossip graph: bean joins, then grows outward. The total dialled
 * set (bootstrap + discovered) is hard-capped at {@link #maxDialledPeers} to respect the
 * 256&nbsp;MB box — each connection costs an ingress thread + per-protocol serving threads +
 * reassembly buffers.
 *
 * <p><b>Dial only DIALABLE gossip (#156).</b> PeerSharing on some nets (magic-164 / Musashi)
 * returns mostly UNDIALABLE addresses — an inbound peer's ephemeral SOURCE port, a CGNAT ({@code
 * 100.64.0.0/10}) or RFC1918 source address, loopback — which every dial to would DIAL-FAIL,
 * silently burning the fan-out cap + connect threads on peers no one can reach. Every discovered
 * peer is therefore gated through {@link PublicPeerFilter#isDialablePeer} (address genuinely public
 * + a plausible stable LISTENING port) BEFORE it is reserved into the dial set; only the survivors
 * count against the cap. Bootstrap peers are operator-chosen and bypass this gate. (A builder that
 * fronts ONLY on a CGNAT address is unreachable by anyone — declining to dial it is correct; that
 * residual reach gap is the builder's NAT, not ours.)
 *
 * <p><b>Wider fan-out (#147, P2.1).</b> The old cap of 10 fanned a forged block out to a narrow,
 * arbitrary slice of the network (the {@code ext_pulls = 0} / hot-peer-promotion gap in the
 * relay-diffusion CSVs — external peers connect warm but never get promoted to BlockFetch-hot). The
 * cap now defaults to {@link #DEFAULT_MAX_DIALLED_PEERS} (20, the ouroboros-network relay
 * <em>active</em> target; {@code Diffusion/Configuration.hs} active&nbsp;20 / established&nbsp;30 /
 * known&nbsp;150) and is tunable via {@code -Dbean.relay.maxDialledPeers} — raise it on a box with
 * proven RSS headroom, lower it back to 10 on a memory-constrained tier (256&nbsp;MB stays the
 * default; do NOT bump to 512&nbsp;MB without a proven OOM). Every dialled downstream is served the
 * FULL responder bundle ({@link N2nResponders} = ChainSync + <b>BlockFetch</b> + KeepAlive), so a
 * warm connection is promoted to hot the instant the downstream runs its BlockFetch initiator
 * against our responder — a wider dialled set is simply more warm connections eligible for that
 * peer-driven promotion.
 *
 * <p><b>Reach, not stake-weighting.</b> This widens + actively serves the fan-out set; it does NOT
 * yet order it by stake. Stake-weighted sampling ({@code LedgerPeers.selectBig} / {@code
 * LedgerPeerDiscovery} in {@code network-protocols}, both crypto-free) needs the per-pool stake as
 * {@code (stake, relays)} data — sourced today only from the ledger's {@code PoolDistribution} via
 * {@code LedgerPeerSource}, a ledger-conway dependency a crypto-free {@code --relay-mode} relay
 * must not fold. The lightweight source that would unblock it is a <em>producer-written</em>
 * peer-snapshot (a {@code LedgerPeerSnapshot} analog: {@code [[accumulatedStake, [relays]], …]})
 * the relay parses to {@code List<PoolRelays>} and feeds to the already-crypto-free {@code
 * LedgerPeers.selectBig} — no ledger fold on the relay. bean has no such writer yet, so the
 * stake-weighted ordering is deferred; PeerSharing gossip + this raised cap give the reach in the
 * meantime.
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
   * #147 (P2.1): the DEFAULT hard cap on concurrently-dialled endpoints (bootstrap +
   * PeerSharing-discovered) — raised from the old 10 to 20, the ouroboros-network relay
   * <em>active</em> target ({@code Diffusion/Configuration.hs} active&nbsp;20). The old 10 fanned a
   * forged block out to a narrow slice of the network; a wider set reaches more downstreams within
   * the diffusion window. Tunable via {@code -Dbean.relay.maxDialledPeers}: keep 256&nbsp;MB the
   * default tier and watch RSS (each connection costs an ingress thread + per-protocol serving
   * threads + reassembly buffers) — raise only on a box with proven headroom, lower back toward 10
   * on a constrained tier. Floored at 1.
   */
  public static final int DEFAULT_MAX_DIALLED_PEERS =
      Math.max(1, Integer.getInteger("bean.relay.maxDialledPeers", 20));

  /**
   * RELAY-13: how many CONSECUTIVE failed dials retire a PeerSharing-DISCOVERED peer — its cap slot
   * is freed and its (reconnecting) dial loop ends. Without this, a discovered peer that goes
   * permanently unreachable keeps an immortal reconnect loop AND its slot forever; after churn the
   * whole {@link #maxDialledPeers}-slot set is dead peers and discovery stops expanding (directly
   * against the #110 "peer the real Musashi SPOs" lever). A single successful handshake resets the
   * count, so a peer that connects then drops (the normal reconnect case) is never evicted — only
   * one that cannot be reached N times running. Bootstrap peers are operator-chosen and NEVER
   * evicted. Default 5 (~75 s at the 15 s reconnect backoff); tunable via {@code
   * -Dbean.relay.maxDialFailures}, floored at 1.
   */
  public static final int DEFAULT_MAX_CONSECUTIVE_DIAL_FAILURES =
      Math.max(1, Integer.getInteger("bean.relay.maxDialFailures", 5));

  /**
   * #97: how many peers to request per PeerSharing round (a word8, 0..255). A small batch — we only
   * need enough to fill the discovered slots under {@link #maxDialledPeers}, and the governor never
   * needs more from a single round.
   */
  private static final int PEER_SHARE_REQUEST_AMOUNT = 10;

  /**
   * A parsed {@code host:port} bootstrap target (host may be a DNS name, resolved at dial time).
   */
  public record Peer(String host, int port) {}

  private final List<Peer> bootstrap;
  private final long networkMagic;
  private final WindowedChainReader window;
  private final IntFunction<List<PeerAddress>> advertise; // the PeerSharing responder's answer
  private final BooleanSupplier running;

  /**
   * #147: the effective cap on concurrently-dialled endpoints for THIS dialer — {@link
   * #DEFAULT_MAX_DIALLED_PEERS} on the production path, overridable via the constructor for tests /
   * a per-relay tune. Bootstrap peers are always dialled (seeded into {@link #dialled} at
   * construction); discovered peers fill the remaining slots up to this cap and no further.
   */
  private final int maxDialledPeers;

  /**
   * #97: every endpoint we currently have a (reconnecting) {@link #dialLoop} for — seeded with the
   * configured bootstrap peers, then GROWN by peers learned over PeerSharing. It is BOTH the de-dup
   * key (we never start a second dial loop for an endpoint already here) AND the cap ledger (its
   * size never exceeds {@link #maxDialledPeers}). This is the dialer's one piece of mutable shared
   * state — several bootstrap connections may learn peers concurrently — so every read/write is
   * guarded by {@code synchronized (dialled)}. The synchronized surface is deliberately tiny: a
   * bounded {@code Set} of {@code host:port} records, touched only when a PeerSharing round
   * returns.
   */
  private final Set<Peer> dialled;

  /**
   * #156: the dial-side dialability gate for PeerSharing-DISCOVERED peers only — {@link
   * PublicPeerFilter#isDialablePeer} on the production path (rejects CGNAT / RFC1918 / loopback
   * source addresses + ephemeral source ports that always DIAL-FAIL), overridable via the
   * constructor for in-process tests (which dial loopback and so must pass a permissive filter).
   * Bootstrap peers are operator-chosen + always dialled — they NEVER pass through this gate.
   */
  private final Predicate<PeerAddress> dialable;

  /**
   * RELAY-13: the consecutive-dial-failure threshold at which a DISCOVERED peer is evicted (its cap
   * slot freed + its dial loop ended). {@link #DEFAULT_MAX_CONSECUTIVE_DIAL_FAILURES} on the
   * production path; a test injects a small value to exercise the eviction quickly.
   */
  private final int maxConsecutiveDialFailures;

  /**
   * The reconnect backoff between dial attempts. {@link #RECONNECT_BACKOFF_MILLIS} on the
   * production path; a test injects a short value so an eviction after {@link
   * #maxConsecutiveDialFailures} failures completes without real-world waits.
   */
  private final long reconnectBackoffMillis;

  /** Production constructor: the fan-out cap defaults to {@link #DEFAULT_MAX_DIALLED_PEERS}. */
  public RelayBootstrapDialer(
      List<Peer> bootstrap,
      long networkMagic,
      WindowedChainReader window,
      IntFunction<List<PeerAddress>> advertise,
      BooleanSupplier running) {
    this(bootstrap, networkMagic, window, advertise, running, DEFAULT_MAX_DIALLED_PEERS);
  }

  /**
   * As above, with an explicit fan-out cap {@code maxDialledPeers} (#147) — the total dialled set
   * (bootstrap + PeerSharing-discovered) never exceeds it. The discovered-peer dial filter (#156)
   * defaults to {@link PublicPeerFilter#isDialablePeer}. Floored at 1 so a mis-set 0/negative can
   * never silence the outbound serve entirely (the always-dialled bootstrap set may still exceed a
   * tiny cap; the cap only bounds DISCOVERED growth).
   */
  public RelayBootstrapDialer(
      List<Peer> bootstrap,
      long networkMagic,
      WindowedChainReader window,
      IntFunction<List<PeerAddress>> advertise,
      BooleanSupplier running,
      int maxDialledPeers) {
    this(
        bootstrap,
        networkMagic,
        window,
        advertise,
        running,
        maxDialledPeers,
        PublicPeerFilter::isDialablePeer);
  }

  /**
   * As above, with an explicit discovered-peer dial filter {@code dialable} (#156). Production
   * wires {@link PublicPeerFilter#isDialablePeer}; in-process tests that dial loopback pass a
   * permissive filter (loopback is not publicly dialable). Only PeerSharing-DISCOVERED peers are
   * gated — bootstrap peers are operator-chosen and always dialled.
   */
  public RelayBootstrapDialer(
      List<Peer> bootstrap,
      long networkMagic,
      WindowedChainReader window,
      IntFunction<List<PeerAddress>> advertise,
      BooleanSupplier running,
      int maxDialledPeers,
      Predicate<PeerAddress> dialable) {
    this(
        bootstrap,
        networkMagic,
        window,
        advertise,
        running,
        maxDialledPeers,
        dialable,
        DEFAULT_MAX_CONSECUTIVE_DIAL_FAILURES,
        RECONNECT_BACKOFF_MILLIS);
  }

  /**
   * As above, with the RELAY-13 eviction knobs {@code maxConsecutiveDialFailures} and {@code
   * reconnectBackoffMillis} injectable — package-private so a test can evict a permanently-
   * unreachable discovered peer quickly (a small failure threshold + a short backoff) rather than
   * waiting out the production 5-failures × 15 s. Production always uses the documented defaults.
   */
  RelayBootstrapDialer(
      List<Peer> bootstrap,
      long networkMagic,
      WindowedChainReader window,
      IntFunction<List<PeerAddress>> advertise,
      BooleanSupplier running,
      int maxDialledPeers,
      Predicate<PeerAddress> dialable,
      int maxConsecutiveDialFailures,
      long reconnectBackoffMillis) {
    this.bootstrap = List.copyOf(bootstrap);
    this.networkMagic = networkMagic;
    this.window = window;
    this.advertise = advertise;
    this.running = running;
    this.maxDialledPeers = Math.max(1, maxDialledPeers);
    this.dialable = dialable;
    this.maxConsecutiveDialFailures = Math.max(1, maxConsecutiveDialFailures);
    this.reconnectBackoffMillis = reconnectBackoffMillis;
    // Seed the cap ledger with the bootstrap peers: they are always dialled, and a
    // PeerSharing-discovered peer that duplicates one must not open a second dial loop.
    this.dialled = new HashSet<>(this.bootstrap);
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

  /**
   * #100: the peers this dialer currently has a (reconnecting) {@link #dialLoop} for — the
   * configured bootstrap relays plus everything learned + dialled over PeerSharing (#97) — as
   * connectable {@link PeerAddress}es ({@code host:listening-port}). These are the authoritative
   * set of <b>dialable</b> peers to gossip over PeerSharing: they are the endpoints WE DIALLED, so
   * each carries the peer's real advertised <em>listening</em> port — unlike the inbound registry's
   * peers ({@link RelayPeerRegistry#knownPublicPeers}), which are keyed by an ephemeral OBSERVED
   * SOURCE port that a remote peer can never dial back on.
   *
   * <p>Snapshots the {@code dialled} set under its lock (a short critical section), then resolves
   * each {@code host:port} to a {@link PeerAddress} OUTSIDE the lock — a bootstrap host may be a
   * DNS name, while a PeerSharing-discovered peer is already a numeric IP literal (for which {@link
   * InetAddress#getByName} performs no lookup). A host that does not currently resolve is skipped
   * rather than throwing (a best-effort gossip seed). Returns an immutable snapshot; ordering is
   * unspecified (backed by a {@code Set}). Side-effect-free apart from the DNS read, mirroring the
   * relay's self-advertise resolution.
   */
  public List<PeerAddress> dialledPeers() {
    List<Peer> snapshot;
    synchronized (dialled) {
      snapshot = new ArrayList<>(dialled);
    }
    List<PeerAddress> out = new ArrayList<>(snapshot.size());
    for (Peer peer : snapshot) {
      try {
        out.add(PeerAddress.of(InetAddress.getByName(peer.host()), peer.port()));
      } catch (UnknownHostException unresolvable) {
        // A bootstrap host that does not resolve right now — skip it; the numeric-IP peers (and
        // any resolvable host) are still shared. A PeerSharing responder must never fault here.
      }
    }
    return List.copyOf(out);
  }

  private void dialLoop(Peer peer) {
    System.out.printf("🌐 relay bootstrap: dialling %s:%d …%n", peer.host(), peer.port());
    // RELAY-13: a bootstrap peer is operator-chosen and retried forever; only a DISCOVERED peer is
    // ever evicted, once it fails to be reached maxConsecutiveDialFailures times in a row.
    boolean evictable = !bootstrap.contains(peer);
    int consecutiveFailures = 0;
    while (running.getAsBoolean()) {
      boolean[] connected = {false}; // set true iff this round completed the N2N handshake
      try {
        serveOnce(peer, () -> connected[0] = true);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        return;
      } catch (RuntimeException dropped) {
        // connection dropped / refused / read timeout — log the reason (was silent) then backoff.
        System.out.printf(
            "🌐 relay bootstrap: %s:%d dial failed (%s) — retry in %ds%n",
            peer.host(), peer.port(), dropped, reconnectBackoffMillis / 1000);
      }
      if (connected[0]) {
        consecutiveFailures =
            0; // reachable this round — a later drop just reconnects, never evicts
      } else if (evictable && ++consecutiveFailures >= maxConsecutiveDialFailures) {
        // RELAY-13: a discovered peer we could not reach N times running — free its cap slot and
        // end
        // this loop so discovery can dial a fresh peer in its place (the #110 lever).
        evict(peer, consecutiveFailures);
        return;
      }
      if (!running.getAsBoolean()) {
        return;
      }
      sleep(reconnectBackoffMillis);
    }
  }

  /**
   * RELAY-13: retire a discovered peer that has become permanently unreachable — remove it from the
   * cap ledger (freeing a slot for a fresh discovery) under the {@code dialled} lock. The caller
   * then returns from the dial loop, so the peer's reconnect thread also ends. Never called for a
   * bootstrap peer.
   */
  private void evict(Peer peer, int failures) {
    synchronized (dialled) {
      dialled.remove(peer);
    }
    System.out.printf(
        "🌐 relay bootstrap: evicting %s:%d after %d consecutive dial failures — freeing its"
            + " slot%n",
        peer.host(), peer.port(), failures);
  }

  /** Dial, handshake, serve the responder bundle + PeerSharing, and hold with KeepAlive probes. */
  private void serveOnce(Peer peer, Runnable onConnected) throws InterruptedException {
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
        return; // refused (wrong magic/version) — backoff + retry (counts as a dial failure)
      }
      // RELAY-13: the peer answered our handshake — it is reachable, so reset its failure count
      // even
      // if the connection later drops (which throws out of the KeepAlive hold below).
      onConnected.run();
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
      // #97 CONSUME side: if this peer advertised PeerSharing willingness, REQUEST a batch of its
      // peers and dial a bounded, de-duplicated subset of the new ones — actively expanding our
      // outbound view of the gossip graph rather than only advertising into it. Runs on its own
      // thread: the PeerSharing request is a blocking round-trip, and a slow/silent responder must
      // never stall the KeepAlive hold below (which keeps the connection from being reaped).
      if (accepted.data().peerSharing() == 1) {
        Mux liveMux = mux;
        Thread.ofVirtual()
            .name("bootstrap-psclient-" + peer.host())
            .start(() -> requestAndExpand(peer, liveMux));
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

  /**
   * #97: request a batch of peers over {@code mux}'s PeerSharing initiator channel, reserve a
   * bounded, de-duplicated subset of the newly-learned ones, and start a reconnecting {@link
   * #dialLoop} for each. Best-effort — a peer that never answers (or drops) is swallowed so it can
   * never take down the serve + KeepAlive hold on this connection.
   */
  private void requestAndExpand(Peer peer, Mux mux) {
    try {
      PeerSharingClient client = new PeerSharingClient(mux.channel(MiniProtocolId.PEER_SHARING));
      List<PeerAddress> learned = client.requestPeers(PEER_SHARE_REQUEST_AMOUNT);
      List<Peer> toDial = reserveNewPeers(learned);
      System.out.printf(
          "🌐 relay bootstrap: learned %d peers from %s, dialling %d new%n",
          learned.size(), peer.host(), toDial.size());
      for (Peer discovered : toDial) {
        if (!running.getAsBoolean()) {
          return;
        }
        Thread.ofVirtual()
            .name("relay-bootstrap-" + discovered.host() + ":" + discovered.port())
            .start(() -> dialLoop(discovered));
      }
    } catch (RuntimeException dropped) {
      // PeerSharing is best-effort: a peer that doesn't answer / the channel dropping must never
      // fail the connection — the serve + KeepAlive hold continues regardless.
      System.out.printf(
          "🌐 relay bootstrap: peer-sharing request to %s:%d failed (%s)%n",
          peer.host(), peer.port(), dropped);
    }
  }

  /**
   * Atomically reserve the peers to newly dial from a PeerSharing reply: drop the undialable ones
   * (#156 — CGNAT / private / loopback source addresses + ephemeral source ports that always
   * DIAL-FAIL), convert the survivors to {@link Peer}s, select the new ones under the cap ({@link
   * #selectNewPeers}), and record them in {@link #dialled}. Guarded so concurrent PeerSharing
   * rounds (one per bootstrap connection) can never race past {@link #maxDialledPeers} nor
   * double-dial the same endpoint.
   */
  private List<Peer> reserveNewPeers(List<PeerAddress> learned) {
    List<Peer> candidates = dialableLearned(learned, dialable);
    synchronized (dialled) {
      List<Peer> accepted = selectNewPeers(candidates, dialled, maxDialledPeers);
      dialled.addAll(accepted);
      return accepted;
    }
  }

  /**
   * #156: filter a batch of PeerSharing-learned {@link PeerAddress}es down to the dialable ones and
   * convert each to a connectable {@link Peer}, preserving input order. A peer the {@code dialable}
   * predicate rejects (undialable gossip — CGNAT / RFC1918 / loopback address, or an ephemeral
   * source port) is dropped BEFORE it can be reserved into the dial set, so it never burns the
   * fan-out cap or a connect thread. Pure + side-effect-free so the filter policy is unit-tested
   * directly.
   */
  static List<Peer> dialableLearned(List<PeerAddress> learned, Predicate<PeerAddress> dialable) {
    List<Peer> candidates = new ArrayList<>(learned.size());
    for (PeerAddress address : learned) {
      if (dialable.test(address)) {
        candidates.add(toPeer(address));
      }
    }
    return candidates;
  }

  /**
   * Pure selection of which freshly-learned peers to newly dial: drop any already in {@code
   * dialled} (already-dialled or a bootstrap peer), drop duplicates within the batch, and stop once
   * the total dialled set would reach {@code maxDialled}. Deterministic and side-effect-free (it
   * does not mutate {@code dialled}) so the de-dup + cap policy is unit-tested directly; the caller
   * records the result under its lock. Returns the accepted peers in input order.
   */
  static List<Peer> selectNewPeers(List<Peer> learned, Set<Peer> dialled, int maxDialled) {
    List<Peer> accepted = new ArrayList<>();
    int room = maxDialled - dialled.size();
    if (room <= 0) {
      return accepted; // already at (or above) the cap — no discovered peer may be added
    }
    // A working set that grows as we accept, so a candidate repeated within the batch — or one
    // equal to an already-dialled peer — is added at most once (Set.add returns false on a dup).
    Set<Peer> seen = new HashSet<>(dialled);
    for (Peer candidate : learned) {
      if (accepted.size() >= room) {
        break; // filled every remaining slot up to the cap
      }
      if (seen.add(candidate)) {
        accepted.add(candidate);
      }
    }
    return accepted;
  }

  /** A learned {@link PeerAddress} as a connectable {@link Peer} ({@code numeric-ip:port}). */
  static Peer toPeer(PeerAddress address) {
    InetSocketAddress socket = address.socketAddress();
    return new Peer(socket.getAddress().getHostAddress(), address.port());
  }

  // ---- test seams (RELAY-13) --------------------------------------------------------------------

  /** Whether {@code peer} currently holds a dial slot (visible for the eviction regression). */
  boolean isDialled(Peer peer) {
    synchronized (dialled) {
      return dialled.contains(peer);
    }
  }

  /**
   * The number of endpoints currently holding a dial slot (visible for the eviction regression).
   */
  int dialledCount() {
    synchronized (dialled) {
      return dialled.size();
    }
  }

  /**
   * Reserve a discovered peer into the cap ledger and start its (reconnecting) dial loop — exactly
   * what {@link #requestAndExpand} does after a PeerSharing round, so the RELAY-13 eviction path is
   * driveable without a live PeerSharing peer. Test seam.
   */
  void startDiscoveredDialLoopForTest(Peer peer) {
    synchronized (dialled) {
      dialled.add(peer);
    }
    Thread.ofVirtual()
        .name("relay-bootstrap-" + peer.host() + ":" + peer.port())
        .start(() -> dialLoop(peer));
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
