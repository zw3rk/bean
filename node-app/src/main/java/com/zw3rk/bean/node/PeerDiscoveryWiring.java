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
package com.zw3rk.bean.node;

import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.util.List;

/**
 * Peer discovery wiring for {@link FullNodeMain}: the ledger-peer target, the dynamic peer
 * supplier, peer-address parsing, and the inbound PeerSharing server.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain} (a pure move; no behaviour change). The
 * logger keeps {@code FullNodeMain}'s name so the log lines are unchanged.
 */
final class PeerDiscoveryWiring {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private PeerDiscoveryWiring() {}

  /**
   * #131: parse a governor {@code host:port} (a RESOLVED ledger-peer IP — v4 or v6) into a {@link
   * com.zw3rk.bean.network.protocols.peersharing.PeerAddress}, or {@code null} if unparseable.
   * {@code getByName} on an IP literal does NOT do DNS, so the peer-sharing query path never
   * blocks.
   */
  static com.zw3rk.bean.network.protocols.peersharing.PeerAddress parsePeerAddress(
      String hostPort) {
    int c = hostPort.lastIndexOf(':');
    if (c <= 0) {
      return null;
    }
    String host = hostPort.substring(0, c);
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    }
    try {
      return com.zw3rk.bean.network.protocols.peersharing.PeerAddress.of(
          java.net.InetAddress.getByName(host), Integer.parseInt(hostPort.substring(c + 1)));
    } catch (RuntimeException | java.net.UnknownHostException e) {
      return null; // unparseable / non-literal host → skip (never shared)
    }
  }

  /**
   * #100: parse a list of {@code host:port} into the set of routable {@link
   * com.zw3rk.bean.network.protocols.peersharing.PeerAddress}es (non-public / unparseable
   * dropped) — used to feed the PeerSharing-discovery component its established/known address sets.
   */
  static java.util.Set<com.zw3rk.bean.network.protocols.peersharing.PeerAddress>
      parseAddressSet(List<String> hostPorts) {
    java.util.Set<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> out =
        new java.util.LinkedHashSet<>();
    for (String hp : hostPorts) {
      var pa = parsePeerAddress(hp);
      if (pa != null
          && com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter.isPublic(pa)) {
        out.add(pa);
      }
    }
    return out;
  }

  /**
   * Boot stage: the #64 warm/hot split — the warm sample size the ledger-peer supplier targets.
   * Extracted verbatim from {@link FullNodeMain#run}; the hot ceiling stays the configured count.
   */
  static int resolveLedgerPeerTarget(boolean warmPool, int hotTarget) {
    int ledgerPeerTarget =
        (warmPool && hotTarget > 0) ? MultiPeerFollower.warmTarget(hotTarget) : hotTarget;
    if (warmPool && hotTarget > 0) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌡️ warm/hot split ON (--warm-pool): oversampling to %d warm peer(s), %d hot"
                  + " ceiling",
              ledgerPeerTarget, hotTarget));
    }
    return ledgerPeerTarget;
  }

  /**
   * Boot stage: #100 — blend PeerSharing-discovered newcomers into the sticky ledger-peer
   * supplier (opt-in). Extracted verbatim from {@link FullNodeMain#run}; returns the sticky
   * supplier unchanged when the flag is off.
   */
  static java.util.function.Supplier<List<String>> resolveDynamicPeers(
      NodeConfig cfg,
      java.util.function.Supplier<List<String>> ledgerStickyPeers,
      List<String> peers,
      NetworkTarget target,
      int ledgerPeerTarget) {
    // #100: live PeerSharing client discovery (opt-in, --peer-sharing-discovery). Ask the peers
    // we
    // currently follow for the peers THEY know (the PeerSharing mini-protocol, id 10), and blend
    // the routable, novel results into the follow set — so the outbound set grows by gossip
    // beyond
    // the on-chain-registered relays --ledger-peers sees (eclipse resistance; finds hidden
    // relays).
    // Default-safe: only when both --ledger-peers (a churnable follow set to blend into) and the
    // flag are on; otherwise dynamicPeers is exactly the prior sticky-ledger supplier.
    java.util.function.Supplier<List<String>> dynamicPeers = ledgerStickyPeers;
    if (cfg.peerSharingDiscovery() && ledgerStickyPeers != null) {
      // Self-exclusion: our own advertised public relays (a peer may share OUR address back).
      final java.util.Set<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> selfSet =
          new java.util.LinkedHashSet<>();
      for (String hp : peers) {
        var pa = parsePeerAddress(hp);
        if (pa != null
            && com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter.isPublic(
                pa)) {
          selfSet.add(pa);
        }
      }
      final java.util.function.Supplier<List<String>> establishedSrc = ledgerStickyPeers;
      final com.zw3rk.bean.network.protocols.peerselection.PeerSharingDiscovery discovery =
          com.zw3rk.bean.network.protocols.peerselection.PeerSharingDiscovery.builder(
                  new com.zw3rk.bean.node.p2p.MuxPeerSharingQuerier(target.magic(), 10_000))
              // The peers we currently follow are who we ask (parsed to PeerAddress, public
              // only).
              .established(() -> parseAddressSet(establishedSrc.get()))
              // Don't re-discover peers already in the follow set.
              .known(() -> parseAddressSet(ledgerStickyPeers.get()))
              .self(selfSet)
              .maxPool(Math.max(64, ledgerPeerTarget * 4))
              .build();
      // A bounded discovery cadence on a virtual thread (cf. policyPeerShareRetryTime ~900s; we
      // probe more often early to bootstrap the pool). Each round asks one followed peer.
      Thread.ofVirtual()
          .name("peer-sharing-discovery")
          // WS78: node-wide: an unhandled failure halts.
          .uncaughtExceptionHandler(NodeFatal.HANDLER)
          .start(
              () -> {
                try {
                  while (true) {
                    Thread.sleep(60_000L);
                    discovery.discoverOnce(Math.min(255, Math.max(8, ledgerPeerTarget)));
                  }
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } catch (RuntimeException e) {
                  LOG.log(
                      System.Logger.Level.WARNING,
                      "[peer-sharing] discovery loop ended: " + e.getMessage());
                }
              });
      // Blend: reserve up to a quarter of the target as audition slots for discovered newcomers,
      // fill the rest from the sticky-ledger set, deduped + capped at the target
      // (SharedPeerBlend).
      final int maxShared = Math.max(1, ledgerPeerTarget / 4);
      dynamicPeers =
          () ->
              com.zw3rk.bean.node.p2p.SharedPeerBlend.blend(
                  ledgerStickyPeers.get(),
                  discovery.poolSupplier().get(),
                  ledgerPeerTarget,
                  maxShared);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🔭 PeerSharing discovery ON: asking followed peers for more, blending up to %d"
                  + " auditioned newcomers into the %d-peer follow set",
              maxShared, ledgerPeerTarget));
    }
    return dynamicPeers;
  }

  /**
   * Boot stage: #131 — advertise PeerSharing and serve the responder on the inbound relay.
   * Extracted verbatim from {@link FullNodeMain#run}.
   */
  static void serveInboundPeerSharing(
      RelayServer relay, java.util.function.Supplier<List<String>> dynamicPeersFinal) {
    // #131: advertise PeerSharingEnabled + serve the responder on the inbound relay, sharing up
    // to
    // n of our resolved public ledger peers (PS-1: never loopback / the reverse-SSH tunnel). This
    // makes peers willing to share OUR address, so more nodes discover and follow us → our forged
    // blocks reach more peers (the diffusion-reach lever; the outbound duplex advertises to
    // match).
    // Setter on the running relay (volatile) — new connections pick it up.
    if (relay != null && dynamicPeersFinal != null) {
      final java.util.function.Supplier<List<String>> shareSrc = dynamicPeersFinal;
      // HC15: hand the responder the WHOLE shareable set; PeerSharingServer picks each reply with
      // upstream's salted, re-salted-every-823-s selection (PeerShareSelection). Cutting it to the
      // first n here made every reply the same fixed prefix.
      relay.servePeerSharing(
          n -> {
            List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> out =
                new java.util.ArrayList<>();
            for (String hp : shareSrc.get()) {
              var pa = parsePeerAddress(hp);
              if (pa != null
                  && com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter
                      .isPublic(pa)) {
                out.add(pa);
              }
            }
            return out;
          });
    }
  }
}
