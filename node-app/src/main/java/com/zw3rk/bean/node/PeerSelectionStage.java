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

import static com.zw3rk.bean.node.PeerDiscoveryWiring.resolveDynamicPeers;
import static com.zw3rk.bean.node.PeerDiscoveryWiring.serveInboundPeerSharing;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.localclient.LedgerReadGate;
import java.nio.file.Path;
import java.util.List;

/**
 * Boot stage 6 of {@link FullNodeMain#run}: curate the follow set — the ledger-peer governor and
 * its DNS chain, the sticky churn, the PeerSharing blend — and serve inbound PeerSharing. It also
 * creates the follower holder and the shared Leios header-format detector the later stages read.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}. The logger keeps {@code
 * FullNodeMain}'s name so the log lines are unchanged.
 */
final class PeerSelectionStage {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private PeerSelectionStage() {}

  /** The context this stage hands to the stages after it. */
  record PeerSelection(
      java.util.function.Supplier<java.util.Set<String>> bigLedgerView,
      java.util.function.Supplier<List<String>> dynamicPeersFinal,
      java.util.concurrent.atomic.AtomicReference<MultiPeerFollower> followerRef,
      com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector,
      List<String> peers) {}

  /**
   * Run this stage. Moved verbatim from {@link FullNodeMain#run}; the statements, their order,
   * the threads they start and the lines they log are unchanged.
   */
  static PeerSelection select(
      BootConfigStage.BootConfig bootConfig,
      LedgerStage.LedgerContext ledgerContext,
      RelayServer relay)
      throws Exception {
    final NodeConfig cfg = bootConfig.cfg();
    final int ledgerPeerTarget = bootConfig.ledgerPeerTarget();
    final LedgerStateTracker ledgerStateTracker = ledgerContext.ledgerStateTracker();
    final String network = bootConfig.network();
    List<String> peers = bootConfig.peers();
    final java.util.List<Path> poolKeysDirs = bootConfig.poolKeysDirs();
    final boolean producerMode = bootConfig.producerMode();
    final NetworkTarget target = bootConfig.target();
    // P2P (--ledger-peers): curate the multi-peer follow set from the governor's sources — the
    // --peers roots plus stake-weighted, DNS-resolved ledger-pool relays. The governor selects;
    // the multi-peer follower connects. The selection is wrapped in a supplier so the follow
    // re-samples it periodically (LIVE churn — eclipse resistance): each cycle re-rolls the
    // stake-weighted sample and re-resolves DNS, and snapshot pools that re-register on-chain
    // gain relays (the snapshot reward-state row carries none) and so become selectable.
    java.util.function.Supplier<List<String>> ledgerPeerSupplier = null;
    // #59: the per-cycle GovernorPeers, cached inside the ledger-peer supplier below so its
    // big-ledger backbone (.bigLedger()) is visible to the follower's FLAG/ENFORCE
    // trim-protection
    // (setBigLedgerView). Both final + always declared so the followMultiPeer call can pass the
    // view unconditionally; the view returns empty until the supplier first seeds the cache (and
    // empty forever on the static --peers path, where there is no backbone to protect).
    final java.util.concurrent.atomic.AtomicReference<
            com.zw3rk.bean.node.p2p.GovernorPeerProvider.GovernorPeers>
        cachedGovernorPeers = new java.util.concurrent.atomic.AtomicReference<>();
    final java.util.function.Supplier<java.util.Set<String>> bigLedgerView =
        () -> {
          com.zw3rk.bean.node.p2p.GovernorPeerProvider.GovernorPeers gp =
              cachedGovernorPeers.get();
          return gp == null ? java.util.Set.of() : gp.bigLedger();
        };
    if (ledgerPeerTarget > 0 && ledgerStateTracker != null) {
      final List<String> roots = peers; // the --peers roots (may be empty)
      // DNS resolver chain (TP-1/2/3/4), inside-out:
      //  - base: NonBlockingDnsResolver (true cancellable UDP, -Dbean.dns.nonblocking) with the
      //    SystemDnsResolver as its fallback, or the SystemDnsResolver directly (default);
      //  - InstrumentedDnsResolver records each REAL lookup's latency + outcome (p50/p99),
      // wrapped
      //    INSIDE the cache so it measures round-trips, not cache hits;
      //  - CachingDnsResolver (10 min positive / 2 min negative) so the per-60s resample stops
      //    re-resolving the same ~hundreds of relays each reconcile.
      // The dedicated platform-thread pool + tight per-lookup/round timeouts that keep dead-relay
      // blocking off the shared carriers (the #104 contention) live in LedgerPeerDiscovery
      // (TP-2/3).
      final var dnsStats =
          new com.zw3rk.bean.network.protocols.peerselection.DnsResolveStats();
      final com.zw3rk.bean.network.protocols.peerselection.DnsResolver dnsBase =
          Boolean.getBoolean("bean.dns.nonblocking")
              ? new com.zw3rk.bean.network.protocols.peerselection.NonBlockingDnsResolver(
                  (int) Math.max(1L, Long.getLong("bean.dns.lookup.timeout.ms", 1_000L)),
                  new com.zw3rk.bean.network.protocols.peerselection.SystemDnsResolver())
              : new com.zw3rk.bean.network.protocols.peerselection.SystemDnsResolver();
      final var cachingDns =
          new com.zw3rk.bean.network.protocols.peerselection.CachingDnsResolver(
              new com.zw3rk.bean.network.protocols.peerselection.InstrumentedDnsResolver(
                  dnsBase, dnsStats),
              600_000L,
              120_000L,
              System::currentTimeMillis);
      final var dns = cachingDns;
      final var rng = new java.util.Random();
      final var tracker = ledgerStateTracker;
      final int peerTarget = ledgerPeerTarget;
      // Self-loop guard: exclude OUR OWN pools' relays from the ledger-peer sample, so the
      // governor
      // never dials our own registered relay — which, behind the inbound reverse-SSH tunnel,
      // loops
      // straight back to us as a useless self-connection (inflates the inbound surface, syncs
      // nothing). Our pool ids are the producer's cold-key Blake2b-224 hashes.
      final java.util.Set<String> ownPoolIds =
          producerMode ? NodeBootstrap.ownPoolIds(poolKeysDirs, network) : java.util.Set.of();
      // #59: also sample the big-ledger backbone (top-90%-stake pools' relays) and RESERVE it
      // into
      // the follow set, so our forged blocks reach the fast-propagating core directly (the
      // non-stake reach lever — diffusion-reach-and-peer-selection.md §5).
      // `governorPeers().all()`
      // is the dial set (includes the backbone); `.bigLedger()` flows through
      // `cachedGovernorPeers`
      // into the follower's FLAG/ENFORCE trim-protection so the backbone is never shed.
      final int bigLedgerTarget = Math.max(2, peerTarget / 4);
      // #110: floor the all-ledger fill at this many DISTINCT ledger upstreams (0 ⇒ off, the
      // preview/preprod default). leios (magic-164) sets it so the σ-under-credited sqrt sample
      // cannot collapse the multi-peer follow to a single hub.
      final int ledgerPeerMinDistinct = cfg.ledgerPeerMinDistinct();
      // S4c (fold-l0 §1.1: PeerSelectionStage:147 → atTip().readCore): the relay sample's
      // ledger projection reads the adopted tip through the LiveLedger — same tracker state,
      // same monitor, no ordering lock (M1). Only the pure pool-relay projection runs inside
      // the read; DNS resolution stays outside it, exactly as today.
      final LedgerReadGate peerLedgerGate =
          LedgerReadGate.overLive(
              ledgerContext.liveLedger()::get,
              LedgerReadGate.over(tracker, tracker::ledgerState));
      ledgerPeerSupplier =
          () -> {
            java.util.List<com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays>
                ledgerPools =
                    peerLedgerGate.read(
                        ls -> com.zw3rk.bean.node.p2p.LedgerPeerSource.poolRelays(ls, ownPoolIds));
            com.zw3rk.bean.node.p2p.GovernorPeerProvider.GovernorPeers gp =
                com.zw3rk.bean.node.p2p.GovernorPeerProvider.governorPeers(
                    roots,
                    ledgerPools,
                    dns,
                    peerTarget,
                    bigLedgerTarget,
                    rng,
                    ledgerPeerMinDistinct);
            cachedGovernorPeers.set(gp); // expose this cycle's backbone to setBigLedgerView
            // TP-1 observability: the cumulative DNS lookup distribution + cache hit-rate, once
            // per
            // reconcile (~60s). p50/p99 of REAL lookups is what sizes the tight timeout (TP-3).
            var dnsSnap = dnsStats.snapshot();
            var dnsCache = cachingDns.cacheStats();
            long dnsUnb =
                com.zw3rk.bean.network.protocols.peerselection.DnsResolveStats
                    .UNBOUNDED_MILLIS;
            LOG.log(
                System.Logger.Level.INFO,
                String.format(
                    "[dns] p50=%s p99=%s p999=%s | n=%d ok=%d empty=%d | cache=%.0f%% (%d hit/%d"
                        + " miss)",
                    dnsSnap.p50Millis() == dnsUnb ? ">10s" : dnsSnap.p50Millis() + "ms",
                    dnsSnap.p99Millis() == dnsUnb ? ">10s" : dnsSnap.p99Millis() + "ms",
                    dnsSnap.p999Millis() == dnsUnb ? ">10s" : dnsSnap.p999Millis() + "ms",
                    dnsSnap.total(),
                    dnsSnap.resolved(),
                    dnsSnap.empty(),
                    dnsCache.hitRate() * 100,
                    dnsCache.hits(),
                    dnsCache.misses()));
            return gp.all();
          };
      peers = ledgerPeerSupplier.get(); // seed the initial follow set (also sizes the registry)
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌐 governor peer set: %d peers (config roots + ledger pools + ~%d big-ledger"
                  + " backbone%s), live churn ON",
              peers.size(),
              bigLedgerTarget,
              ownPoolIds.isEmpty() ? "" : ", excluding " + ownPoolIds.size() + " own pool(s)"));
    }
    // Sticky follow set (#61): keep ~75% of peers across reconciles so they stay hot and our
    // forged blocks have peers to diffuse to the instant we forge (the orphan cause #60 was a
    // 0-pull block whose peers were all freshly churned/cold); re-roll 25% each cycle for eclipse
    // resistance and to pick up newly-registered relays. #76: rank that retention by DELIVERY —
    // protect the peers actually serving us the tip (MultiPeerFollower.servedAtMillis) over the
    // cold/silent ones, instead of dropping by recency-of-addition (the lag-sawtooth cause). The
    // follower doesn't exist yet here, so read its metric through a holder set once it's created.
    final java.util.concurrent.atomic.AtomicReference<MultiPeerFollower> followerRef =
        new java.util.concurrent.atomic.AtomicReference<>();
    // #168 (LX2): the shared Dijkstra Leios header-format detector. The follow path (single- or
    // multi-peer) feeds it the format of every header adopted into bean's canonical chain; in
    // --leios-header-mode auto each producing pool's ForgeLoop reads its verdict, so the forge
    // auto-switches 10→12-field the instant the network definitively moves — no flag flip, no
    // redeploy. Created unconditionally (observing is harmless); only a producer in AUTO reads
    // it.
    final com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector =
        new com.zw3rk.bean.consensus.LeiosHeaderFormatDetector();
    // adoption-latency.md Part B / Increment 3: which per-peer signal StickyPeers protects by.
    // ADOPTION (default): last adopted-run delivery (#76) with a 180 s hot window —
    // byte-identical.
    // TIP_DELIVERY: a tip-delivery-lag-derived "served at" (fast deliverers look freshly served),
    // with a small hot window that acts as the lag cutoff so a peer within it of the fastest
    // deliverer is protected and the slower ones churn first.
    final boolean rankByTipDelivery = cfg.peerRank() == NodeConfig.PeerRankMode.TIP_DELIVERY;
    final long stickyHotWindowMillis = rankByTipDelivery ? 3_000L : 180_000L;
    final java.util.function.ToLongFunction<String> peerServedAt =
        p -> {
          MultiPeerFollower f = followerRef.get();
          if (f == null) {
            return Long.MIN_VALUE;
          }
          return rankByTipDelivery ? f.tipDeliveryServedAtMillis(p) : f.servedAtMillis(p);
        };
    // #144 follow stability: the peers actually connected right now are the retention base for
    // the
    // proactive churn — a peer PeerHealth just evicted is no longer connected, so it frees its
    // slot
    // for a fresh top-up on the next poll (DEAD-eviction latency unchanged; no dead peer
    // lingers).
    final java.util.function.Supplier<java.util.Set<String>> liveConnectedPeers =
        () -> {
          MultiPeerFollower f = followerRef.get();
          return f == null ? java.util.Set.of() : f.connectedPeers();
        };
    // #144: drive the proactive follow-set churn on the slow PeerSelection/Churn.hs cadence
    // (deadline 3300 s + jitter, configurable) instead of re-rolling 25 % of the set every ~60 s
    // reconcile — the every-few-slots peer thrash that kept the adopted tip stale. Retention is
    // keyed on real tip-delivery (peerServedAt); DEAD peers are still evicted fast by PeerHealth.
    // --churn-interval-seconds 0 reverts to the legacy per-reconcile fast churn (instant
    // rollback).
    final int churnIntervalSeconds = cfg.churnIntervalSeconds();
    final java.util.function.Supplier<List<String>> ledgerStickyPeers;
    if (ledgerPeerSupplier == null) {
      ledgerStickyPeers = null;
    } else if (churnIntervalSeconds <= 0) {
      ledgerStickyPeers =
          com.zw3rk.bean.node.p2p.StickyPeers.wrap(
              ledgerPeerSupplier, ledgerPeerTarget, 0.25, peerServedAt, stickyHotWindowMillis);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌀 follow-set churn: LEGACY 25%%-per-reconcile fast churn"
                  + " (--churn-interval-seconds 0)"));
    } else {
      var churnCadence =
          com.zw3rk.bean.network.protocols.peerselection.ChurnCadence.forInterval(
              churnIntervalSeconds * 1000L, System::currentTimeMillis, new java.util.Random());
      ledgerStickyPeers =
          com.zw3rk.bean.node.p2p.StickyPeers.cadenced(
              ledgerPeerSupplier,
              ledgerPeerTarget,
              churnCadence,
              liveConnectedPeers,
              peerServedAt,
              stickyHotWindowMillis,
              System::currentTimeMillis);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌀 follow-set churn: slow cadence ~%ds (+jitter), tip-delivery-keyed,"
                  + " DEAD-fast-evict (#144)",
              churnIntervalSeconds));
    }

    java.util.function.Supplier<List<String>> dynamicPeers =
        resolveDynamicPeers(cfg, ledgerStickyPeers, peers, target, ledgerPeerTarget);
    final java.util.function.Supplier<List<String>> dynamicPeersFinal = dynamicPeers;

    serveInboundPeerSharing(relay, dynamicPeersFinal);
    return new PeerSelection(
        bigLedgerView,
        dynamicPeersFinal,
        followerRef,
        leiosHeaderDetector,
        peers);
  }
}
