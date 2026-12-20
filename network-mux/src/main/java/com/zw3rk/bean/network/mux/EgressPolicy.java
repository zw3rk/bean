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
package com.zw3rk.bean.network.mux;

import java.net.InetAddress;
import java.util.Locale;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * The node-wide N2N egress policy every {@link Mux} is handed to as it is built ({@link
 * Mux#attachEgress}): the instrumentation meter, the node budget ({@link EgressBudget}, null when
 * egress is unscheduled) with its credit buckets ({@link EgressCredit}), and the standing
 * upstream's rank rule reads (local root, partner, other).
 *
 * <p>Each attached connection gets a rule from {@link EgressCredit#rule}: its standing (a local
 * root by IP or dialled name, else a partner by {@link Mux#partnerAt}, else other), its pools'
 * buckets by IP (port ignored, as upstream's {@code sockAddrWithoutPort}), and its own bucket,
 * locked for the stranger lock from now. Keep-alive and LeiosNotify bytes are never charged ({@code
 * cardano-node/src/Cardano/Node/Run.hs:1083-1086} at {@code b004fe0c}).
 *
 * <p><b>Why process-global.</b> Upstream's budget is node-global (one bucket shared by every N2N
 * mux, {@code ouroboros-network/lib/Ouroboros/Network/Diffusion.hs:265-281}); bean builds N2N muxes
 * at more than a dozen dial sites across four modules plus the inbound listener, all through {@link
 * Mux#connectTcp} or {@code RelayServer}. Installing the policy once at boot reaches every one of
 * them without threading it through each call site. Nothing installed (tests, tools) is exactly the
 * previous behaviour.
 */
public final class EgressPolicy {

  private static volatile EgressPolicy installed;

  /** Install {@code next} (null uninstalls); returns the previous policy. */
  public static EgressPolicy install(EgressPolicy next) {
    EgressPolicy prev = installed;
    installed = next;
    return prev;
  }

  /** The installed policy, or null. */
  public static EgressPolicy installed() {
    return installed;
  }

  /**
   * Upstream's {@code esTenureThreshold}: two deadline churn rounds at their longest (3300 s + 600
   * s of fuzz each) plus the deactivation timeout (300 s) = 8100 s
   * (ouroboros-network/lib/Ouroboros/Network/Diffusion/Configuration.hs:132-135).
   */
  public static final long DEFAULT_TENURE_NANOS =
      java.util.concurrent.TimeUnit.SECONDS.toNanos(2 * (3300 + 600) + 300);

  /*
   * The scheduled-lane protocols whose bytes never count against a credit bucket: keep-alive and
   * the Leios notifications, "what a client cannot drive to volume" (Run.hs:1083-1086:
   * [keepAliveMiniProtocolNum, leiosNotifyMiniProtocolNum]). They still wait for the budget at
   * their connection's tier. The Leios numbers depend on the wire, and the bulk fetch must never
   * be among them: on the demo wire (rc-2026w4x, upstream's numbering) LeiosNotify is 18 and
   * LeiosFetch 19 (DemoLeiosNotify/DemoLeiosFetch.MINI_PROTOCOL_ID); on bean's provisional CIP wire
   * the notifications are announce, block-notify and votes on the bean-local ids 0x4C01/0x4C02/
   * 0x4C04 (fetch 0x4C03 is charged), votes riding LeiosNotify upstream. PerasCert(16)/PerasVote(17)
   * are charged on every wire: a vote/cert flood must count against credit.
   */

  /** Uncharged without Leios: keep-alive only. */
  public static final Set<Integer> UNCHARGED_NO_LEIOS = Set.of(MiniProtocolId.KEEP_ALIVE.number());

  /** Uncharged on the demo wire: keep-alive and LeiosNotify (18); LeiosFetch (19) is charged. */
  public static final Set<Integer> UNCHARGED_DEMO_WIRE =
      Set.of(MiniProtocolId.KEEP_ALIVE.number(), MiniProtocolId.DEMO_LEIOS_NOTIFY.number());

  /** Uncharged on the provisional CIP wire: keep-alive, announce, block-notify, votes. */
  public static final Set<Integer> UNCHARGED_CIP_WIRE =
      Set.of(
          MiniProtocolId.KEEP_ALIVE.number(),
          MiniProtocolId.LEIOS_ANNOUNCE.number(),
          MiniProtocolId.LEIOS_BLOCK_NOTIFY.number(),
          MiniProtocolId.LEIOS_VOTES.number());

  private final EgressMeter meter;
  private final Set<Integer> uncharged;
  private final EgressBudget budget;
  private final EgressCredit credit;
  private final long tenureNanos;
  private final LongSupplier clock;
  private volatile Set<InetAddress> localRootAddresses;
  private volatile Set<String> localRootHosts;

  /**
   * @param meter the instrumentation meter, or null for none
   * @param localRootAddresses the resolved addresses of the configured local roots
   * @param localRootHosts their configured host names (matched against a dial's host string)
   */
  public EgressPolicy(
      EgressMeter meter,
      Set<InetAddress> localRootAddresses,
      Set<String> localRootHosts,
      long tenureNanos,
      LongSupplier clock) {
    this(
        meter,
        null,
        null,
        UNCHARGED_NO_LEIOS,
        localRootAddresses,
        localRootHosts,
        tenureNanos,
        clock);
  }

  /**
   * @param budget the node budget, or null for unscheduled egress (meter only)
   * @param credit the credit buckets the rules read; required with a budget
   * @param uncharged the protocols never charged to credit on this node's wire (one of the {@code
   *     UNCHARGED_*} sets)
   */
  public EgressPolicy(
      EgressMeter meter,
      EgressBudget budget,
      EgressCredit credit,
      Set<Integer> uncharged,
      Set<InetAddress> localRootAddresses,
      Set<String> localRootHosts,
      long tenureNanos,
      LongSupplier clock) {
    if (budget != null && credit == null) {
      throw new IllegalArgumentException("a scheduled policy needs its credit buckets");
    }
    this.meter = meter;
    this.uncharged = Set.copyOf(uncharged);
    this.budget = budget;
    this.credit = credit;
    this.tenureNanos = tenureNanos;
    this.clock = clock;
    this.localRootAddresses = Set.copyOf(localRootAddresses);
    this.localRootHosts = lower(localRootHosts);
  }

  private static Set<String> lower(Set<String> hosts) {
    return hosts.stream()
        .map(h -> h.toLowerCase(Locale.ROOT))
        .collect(java.util.stream.Collectors.toUnmodifiableSet());
  }

  public EgressMeter meter() {
    return meter;
  }

  /** The protocols this policy never charges to credit. */
  public Set<Integer> uncharged() {
    return uncharged;
  }

  /** The node budget, or null when egress is unscheduled. */
  public EgressBudget budget() {
    return budget;
  }

  /** The credit buckets, or null when egress is unscheduled. */
  public EgressCredit credit() {
    return credit;
  }

  /** Replace the local roots' resolved addresses (a periodic re-resolution). */
  public void localRootAddresses(Set<InetAddress> addresses) {
    this.localRootAddresses = Set.copyOf(addresses);
  }

  public Set<InetAddress> localRootAddresses() {
    return localRootAddresses;
  }

  /**
   * Whether a connection to {@code remote} (dialled as {@code dialedHost}, null for an inbound one)
   * is a local root: its IP is a configured local root's, port ignored, or it was dialled by a
   * configured name.
   */
  public boolean isLocalRoot(InetAddress remote, String dialedHost) {
    if (remote != null && localRootAddresses.contains(remote)) {
      return true;
    }
    return dialedHost != null && localRootHosts.contains(dialedHost.toLowerCase(Locale.ROOT));
  }

  /** The tier the standing alone gives (no credit): what the meter labels without a budget. */
  EgressTier standingTier(Mux mux, InetAddress remote, String dialedHost, long now) {
    if (isLocalRoot(remote, dialedHost)) {
      return EgressTier.LOCAL_ROOT;
    }
    return mux.partnerAt(now, tenureNanos) ? EgressTier.PARTNER : null;
  }

  /** The standing upstream's rank rule reads (Diffusion.hs:521-532). */
  EgressCredit.Standing standing(Mux mux, InetAddress remote, String dialedHost, long now) {
    if (isLocalRoot(remote, dialedHost)) {
      return EgressCredit.Standing.LOCAL_ROOT;
    }
    return mux.partnerAt(now, tenureNanos)
        ? EgressCredit.Standing.PARTNER
        : EgressCredit.Standing.OTHER;
  }

  /** Configure {@code mux} for this policy. */
  void attach(Mux mux, InetAddress remote, String dialedHost) {
    if (budget != null) {
      EgressRule rule =
          credit.rule(
              remote, now -> standing(mux, remote, dialedHost, now), clock.getAsLong(), uncharged);
      EgressBudget.Connection conn = budget.register(rule);
      mux.egressConnection(conn);
      if (meter != null) {
        mux.egressMeter(meter);
        mux.egressTier(conn::lastTierNumber);
      }
      return;
    }
    if (meter == null) {
      return;
    }
    mux.egressMeter(meter);
    mux.egressTier(
        () -> {
          EgressTier t = standingTier(mux, remote, dialedHost, clock.getAsLong());
          return t == null ? EgressTier.UNRANKED_NUMBER : t.number();
        });
  }
}
