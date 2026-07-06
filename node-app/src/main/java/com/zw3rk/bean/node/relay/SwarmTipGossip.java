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

import com.zw3rk.bean.network.protocols.Point;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ConcurrentHashMap;

/**
 * SW-1b leading-tip gossip: the swarm's aggregated view of the <b>fleet-max</b> chain tip, learned
 * from the tips its own per-sibling follows advertise (ADR-0038 / {@code
 * lode/plan/relay-swarm-bidirectional-rework.md} §3.2). Each swarm follower already sees every
 * sibling's advertised {@code Tip} on its ChainSync intersect/roll-forward; it reports that tip
 * here, so a machine cheaply learns which sibling holds the highest tip — <b>without</b> every
 * machine dialing every peer or a dedicated gossip protocol. That fleet-max is the missing
 * <b>absolute-lag reference</b> the frozen-stale bug lacked: a follower stranded behind a frozen
 * upstream (all {@code Δ=0}, no {@code IntersectNotFound} to trip {@code reanchorAhead}) can
 * compare its own served tip against the fleet-max and, when it is genuinely behind, direct a
 * re-anchor to the machine holding that max (see {@link SwarmBackhaulWatchdog}).
 *
 * <p><b>Why per-host, newest-observation-wins.</b> A sibling's tip both advances (normal) and can
 * roll back (a small reorg), so the map keeps the <em>latest</em> observation per host rather than
 * a per-host monotone max — a sibling that reorged to a lower tip must not pin an ever-stale max.
 * Across hosts the leader is the highest still-fresh observation.
 *
 * <p><b>TTL — a departed sibling must not pin a ghost leader.</b> A machine that scaled down or
 * wedged stops being re-observed; its last (possibly highest) tip must <em>expire</em> so the
 * fleet-max falls back to a live sibling instead of chasing a leader that no longer answers. Every
 * observation carries its {@code nanoTime}; a reading older than {@code ttlNanos} is ignored by
 * {@link #leadingTip}/{@link #fleetMaxBlockNo}. The TTL is set well above the swarm's
 * discovery/follow cadence so a briefly-quiet-but-live sibling is not dropped.
 *
 * <p><b>Origin is not a tip.</b> An {@link Point#ORIGIN} / negative-block observation (an empty /
 * not-yet-synced sibling) is never recorded — it can never be a leader and must never be offered as
 * a re-anchor target (that is exactly the #33 wipe-cascade shape this whole line guards against).
 *
 * <p><b>Thread-safety.</b> Reported to by many follower virtual threads and read by the watchdog +
 * heartbeat; a {@link ConcurrentHashMap} of immutable {@link Observed} records is the confined
 * mutable surface (no {@code static} state). Reads are lock-free snapshots.
 */
final class SwarmTipGossip {

  /** The fleet-leading sibling: the host holding the highest still-fresh advertised tip. */
  record Leader(String host, long blockNo, Point point) {}

  /** One observation of a sibling's advertised tip, stamped with the observing instant. */
  private record Observed(long blockNo, Point point, long atNanos) {}

  private final long ttlNanos;
  private final Map<String, Observed> byHost = new ConcurrentHashMap<>();

  /**
   * @param ttlNanos how long a sibling's last-observed tip stays eligible to be the fleet-max
   *     before it is treated as stale (must be positive); set well above the follow/discovery
   *     cadence so a briefly-quiet live sibling is not dropped
   */
  SwarmTipGossip(long ttlNanos) {
    if (ttlNanos <= 0) {
      throw new IllegalArgumentException("gossip TTL must be positive: " + ttlNanos);
    }
    this.ttlNanos = ttlNanos;
  }

  /**
   * Record {@code host}'s advertised tip observed at {@code nowNanos}. An origin / negative-block
   * tip (an empty sibling) is ignored — it can never be a leader. The newest observation per host
   * replaces the previous (a sibling may have rolled back), so the map never pins a stale per-host
   * max.
   */
  void observe(String host, long blockNo, Point point, long nowNanos) {
    if (blockNo < 0 || point == null || point.isOrigin()) {
      return; // an empty / not-yet-synced sibling is not a tip
    }
    byHost.put(host, new Observed(blockNo, point, nowNanos));
  }

  /** Drop a departed sibling immediately (a follower whose peer left the discovery set). */
  void forget(String host) {
    byHost.remove(host);
  }

  /**
   * The fleet-leading sibling as of {@code nowNanos}: the host whose still-fresh (within {@code
   * ttlNanos}) observation has the highest block number, ties broken by the newest observation.
   * Empty when nothing fresh is known (a lone machine, or every sibling's reading has expired).
   */
  Optional<Leader> leadingTip(long nowNanos) {
    String bestHost = null;
    Observed best = null;
    for (Map.Entry<String, Observed> e : byHost.entrySet()) {
      Observed o = e.getValue();
      if (nowNanos - o.atNanos() > ttlNanos) {
        continue; // expired — a departed / long-silent sibling must not pin the max
      }
      if (best == null
          || o.blockNo() > best.blockNo()
          || (o.blockNo() == best.blockNo() && o.atNanos() > best.atNanos())) {
        best = o;
        bestHost = e.getKey();
      }
    }
    return best == null
        ? Optional.empty()
        : Optional.of(new Leader(bestHost, best.blockNo(), best.point()));
  }

  /** The fleet-max block number as of {@code nowNanos} (the heartbeat's absolute-lag reference). */
  OptionalLong fleetMaxBlockNo(long nowNanos) {
    return leadingTip(nowNanos).stream().mapToLong(Leader::blockNo).max();
  }

  /** The number of siblings currently tracked (fresh or not) — observability / tests. */
  int size() {
    return byHost.size();
  }
}
