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
package com.zw3rk.bean.node.p2p;

import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.network.protocols.peerselection.DnsResolver;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeerDiscovery;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.LedgerPeersKind;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peerselection.PublicAddressFilter;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.net.InetSocketAddress;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.random.RandomGenerator;

/**
 * Produces the <b>governor-driven peer set</b> the node follows — a stake-weighted,
 * eclipse-resistant mix instead of a static relay list. It combines the configured root peers
 * (always kept) with ledger peers: the registered pools' relays ({@link LedgerPeerSource}),
 * stake-weighted-sampled and DNS-resolved ({@link LedgerPeerDiscovery}) to {@code host:port}
 * strings the multi-peer follow dials. This wires the P2P peer selection into the node without
 * replacing the follow machinery: the governor <em>selects</em>, the existing follower
 * <em>connects</em>.
 *
 * <p>This is the initial-selection form. Live churn (continuously rotating the followed set via the
 * {@code PeerSelectionLoop}) needs the follower to accept a dynamic peer supplier — a documented
 * follow-up. Today the snapshot pools carry no relays (only re-registered/new pools do), so the
 * ledger contribution grows as the node follows; the root peers guarantee a working set meanwhile.
 */
public final class GovernorPeerProvider {

  private GovernorPeerProvider() {}

  /** Governor-curated peers from the live ledger state (current-epoch stake-weighted pools). */
  public static List<String> peers(
      List<String> rootPeers,
      LedgerState ledgerState,
      DnsResolver resolver,
      int targetCount,
      RandomGenerator rng) {
    return peers(rootPeers, ledgerState, resolver, targetCount, rng, java.util.Set.of());
  }

  /**
   * As above, excluding our own pools' relays ({@code excludePoolIdsHex}) from the ledger sample,
   * so a producing node never dials its own registered relay (which loops back through the inbound
   * tunnel as a useless self-connection — see {@link LedgerPeerSource#poolRelays(LedgerState,
   * java.util.Set)}).
   */
  public static List<String> peers(
      List<String> rootPeers,
      LedgerState ledgerState,
      DnsResolver resolver,
      int targetCount,
      RandomGenerator rng,
      java.util.Set<String> excludePoolIdsHex) {
    return peers(
        rootPeers,
        LedgerPeerSource.poolRelays(ledgerState, excludePoolIdsHex),
        resolver,
        targetCount,
        rng);
  }

  /**
   * The testable core: root peers (kept, first) plus stake-weighted ledger peers sampled from
   * {@code ledgerPools} and resolved, deduplicated and capped at {@code targetCount}.
   */
  public static List<String> peers(
      List<String> rootPeers,
      List<PoolRelays> ledgerPools,
      DnsResolver resolver,
      int targetCount,
      RandomGenerator rng) {
    Set<String> out = new LinkedHashSet<>(rootPeers); // roots always included, first
    int want = targetCount - out.size();
    if (want > 0 && !ledgerPools.isEmpty()) {
      // Oversample (draws repeat across pools and some relays won't resolve), then take to target.
      Set<PeerAddress> sampled =
          LedgerPeerDiscovery.discover(rng, ledgerPools, want * 2, LedgerPeersKind.ALL, resolver);
      for (PeerAddress p : sampled) {
        if (out.size() >= targetCount) {
          break;
        }
        // PS-1: a ledger-discovered relay is untrusted (anyone can register a pool advertising a
        // relay that points at a victim or our own loopback) — admit only routable public ones.
        // Roots above are operator-configured and intentionally not filtered (devnet / tunnel).
        if (PublicAddressFilter.isPublic(p)) {
          out.add(hostPort(p));
        }
      }
    }
    return List.copyOf(out);
  }

  /**
   * The governor-curated peer set, partitioned: {@code all} is the full dial set (roots first, then
   * the reserved big-ledger backbone, then the sqrt-weighted all-ledger fill), and {@code
   * bigLedger} is the subset of {@code all} that is the big-ledger backbone (top-90%-stake pools).
   * The follower dials {@code all}; {@code bigLedger} flags which of those are the fast-propagating
   * core a forged block must reach (see {@code diffusion-reach-and-peer-selection.md} §5).
   */
  public record GovernorPeers(List<String> all, Set<String> bigLedger) {
    public GovernorPeers {
      all = List.copyOf(all); // preserve order (roots first); immutable snapshot
      bigLedger = Set.copyOf(bigLedger);
    }
  }

  /**
   * Governor-curated peers <b>plus the big-ledger backbone</b> from the live ledger state. Unlike
   * {@link #peers}, this also samples the top-90%-stake pools ({@link LedgerPeersKind#BIG}) and
   * <em>reserves</em> their resolved relays: they are always included so forged blocks reach the
   * fast-propagating core, never dropped by the {@code targetCount} cap. {@code excludePoolIdsHex}
   * drops our own pools (no self-dialing — see {@link LedgerPeerSource#poolRelays}).
   */
  public static GovernorPeers governorPeers(
      List<String> rootPeers,
      LedgerState ledgerState,
      DnsResolver resolver,
      int targetCount,
      int bigLedgerCount,
      Set<String> excludePoolIdsHex,
      RandomGenerator rng) {
    return governorPeers(
        rootPeers, ledgerState, resolver, targetCount, bigLedgerCount, excludePoolIdsHex, rng, 0);
  }

  /**
   * As above, with an upstream-DIVERSITY floor (#110, {@code --ledger-peer-min-distinct}): the
   * all-ledger fill guarantees at least {@code minDistinctUpstreams} distinct ledger peers even
   * when the σ fold under-credits SPO stake and the sqrt weighting would collapse the sample to one
   * hub (the leios / magic-164 single-upstream degeneration). {@code minDistinctUpstreams == 0}
   * (the default overload above, used by preview/preprod) leaves the stake-weighted path
   * byte-identical.
   */
  public static GovernorPeers governorPeers(
      List<String> rootPeers,
      LedgerState ledgerState,
      DnsResolver resolver,
      int targetCount,
      int bigLedgerCount,
      Set<String> excludePoolIdsHex,
      RandomGenerator rng,
      int minDistinctUpstreams) {
    return governorPeers(
        rootPeers,
        LedgerPeerSource.poolRelays(ledgerState, excludePoolIdsHex),
        resolver,
        targetCount,
        bigLedgerCount,
        rng,
        minDistinctUpstreams);
  }

  /**
   * The testable core: build {@link GovernorPeers} from {@code ledgerPools}. The big-ledger
   * backbone (top-90% stake, {@link LedgerPeersKind#BIG}) is sampled and resolved <b>first</b> and
   * reserved into {@code all} — so it survives the {@code targetCount} cap — then the roots (kept,
   * first) and the sqrt-weighted all-ledger sample ({@link LedgerPeersKind#ALL}) fill the remaining
   * budget up to {@code targetCount}. {@code bigLedger} is the resolved backbone, a subset of
   * {@code all}.
   *
   * <p>With {@code bigLedgerCount == 0} no big sampling runs, so the RNG is consumed exactly as
   * {@link #peers} would and {@code all} is byte-identical to the legacy all-ledger output.
   */
  public static GovernorPeers governorPeers(
      List<String> rootPeers,
      List<PoolRelays> ledgerPools,
      DnsResolver resolver,
      int targetCount,
      int bigLedgerCount,
      RandomGenerator rng) {
    return governorPeers(rootPeers, ledgerPools, resolver, targetCount, bigLedgerCount, rng, 0);
  }

  /**
   * The testable core, with the upstream-diversity floor (#110). {@code minDistinctUpstreams} is
   * applied to the ALL fill only (the big-ledger backbone is already stake-selected): the
   * all-ledger pass guarantees at least that many distinct ledger peers even when σ under-credit
   * collapses the sqrt-weighted sample. {@code minDistinctUpstreams == 0} keeps the ALL pass
   * byte-identical to the legacy stake-weighted output (preview/preprod).
   */
  public static GovernorPeers governorPeers(
      List<String> rootPeers,
      List<PoolRelays> ledgerPools,
      DnsResolver resolver,
      int targetCount,
      int bigLedgerCount,
      RandomGenerator rng,
      int minDistinctUpstreams) {
    // 1. Big-ledger backbone first — reserved slots that the targetCount cap below never reclaims.
    //    No diversity floor here: the backbone is deliberately the top-stake core.
    Set<String> big = new LinkedHashSet<>();
    collectResolved(
        big, rng, ledgerPools, bigLedgerCount, LedgerPeersKind.BIG, resolver, bigLedgerCount, 0);

    // 2. The full set: roots first, then the reserved backbone, then the sqrt-weighted all-ledger
    //    fill up to targetCount (the backbone already in `all` cannot be evicted by this fill). The
    //    diversity floor (bounded by the remaining budget) applies to this ALL pass.
    Set<String> all = new LinkedHashSet<>(rootPeers);
    all.addAll(big);
    int allBudget = targetCount - all.size();
    collectResolved(
        all,
        rng,
        ledgerPools,
        allBudget,
        LedgerPeersKind.ALL,
        resolver,
        targetCount,
        Math.max(0, Math.min(minDistinctUpstreams, allBudget)));

    return new GovernorPeers(List.copyOf(all), big);
  }

  /**
   * Oversample {@code count} ledger peers of {@code kind}, resolve, filter to routable public
   * addresses (PS-1 — discovered relays are untrusted), and add their {@code host:port} to {@code
   * into} until it reaches {@code cap}. A no-op when {@code count <= 0} or there are no pools, so
   * it consumes no RNG in that case (matching {@link #peers}'s guard). Shared by the BIG and ALL
   * passes. {@code minDistinct} enforces the upstream-diversity floor (#110): {@code 0} keeps the
   * legacy stake-weighted behaviour exactly.
   */
  private static void collectResolved(
      Set<String> into,
      RandomGenerator rng,
      List<PoolRelays> pools,
      int count,
      LedgerPeersKind kind,
      DnsResolver resolver,
      int cap,
      int minDistinct) {
    if (count <= 0 || pools.isEmpty()) {
      return;
    }
    // Oversample (draws repeat across pools and some relays won't resolve), then take up to `cap`.
    Set<PeerAddress> sampled =
        LedgerPeerDiscovery.discover(rng, pools, count * 2, kind, resolver, minDistinct);
    for (PeerAddress p : sampled) {
      if (into.size() >= cap) {
        break;
      }
      if (PublicAddressFilter.isPublic(p)) {
        into.add(hostPort(p));
      }
    }
  }

  /** A {@link PeerAddress} as the {@code host:port} the follow's {@code tcpFactory} parses. */
  static String hostPort(PeerAddress peer) {
    InetSocketAddress sa = peer.socketAddress();
    return sa.getHostString() + ":" + sa.getPort();
  }
}
