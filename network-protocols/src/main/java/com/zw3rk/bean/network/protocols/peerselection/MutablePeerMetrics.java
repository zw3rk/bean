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
package com.zw3rk.bean.network.protocols.peerselection;

import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The peer-selection layer's own observations of peer quality, feeding {@link
 * PeerSelectionPolicy#byQuality}: connection failures (a failing peer is worse), the tepid flag (a
 * peer just demoted hot→warm is a worse re-promotion/keep candidate), and — the realised
 * cardano-node hot-peer ranking ({@code upstreamyness + fetchynessBlocks}; ouroboros-network's
 * {@code policyPickHotPeersToDemote}) — two delivery signals:
 *
 * <ul>
 *   <li><b>delivery recency</b> ({@code upstreamyness}, {@link #markServed}): a peer that recently
 *       served us a fresh tip/block is a better keep candidate (the "keep the fast peers" signal);
 *   <li><b>fetch recency</b> ({@code fetchynessBlocks}, {@link #markFetched}): a peer we recently
 *       {@code BlockFetch}'d adopted blocks from contributed to the chain we hold — also worth
 *       keeping.
 * </ul>
 *
 * <p>Both are decaying <em>bonuses</em> windowed by {@link #DELIVER_WINDOW_NANOS}: they lapse
 * unless the peer keeps delivering/being-fetched-from, so a once-fast-then-quiet peer drifts back
 * to neutral and is eligible for churn. The fetch bonus is a flat {@link #FETCH_WEIGHT} (the block
 * count only gates whether a real fetch happened — {@code blocks <= 0} records nothing); it mirrors
 * {@link #markServed}'s flat recency bonus rather than accumulating per-block, keeping the combined
 * positive signal bounded.
 *
 * <p>Backed by concurrent maps so the control loop + the capture/follow path can update it freely
 * (the follow marks served/fetched on an adoption; the loop marks failures/tepid). Quality combines
 * the signals: failures/tepid are non-positive, delivery + fetch are small positives whose sum
 * ({@link #DELIVER_WEIGHT} + {@link #FETCH_WEIGHT}) stays strictly below one {@link #FAIL_WEIGHT} —
 * so failures still dominate (a recently-served-and-fetched but failing peer ranks below a pristine
 * one), but among healthy peers the recent deliverers/contributors win.
 */
public final class MutablePeerMetrics implements PeerMetrics {

  /** Quality lost per connection failure. */
  public static final double FAIL_WEIGHT = 1.0;

  /** Quality lost while a peer is flagged tepid (recently demoted) — ½ a failure. */
  public static final double TEPID_WEIGHT = 0.5;

  /**
   * Quality gained while a peer is a recent deliverer — ¼ a failure (never outweighs a failure).
   */
  public static final double DELIVER_WEIGHT = 0.25;

  /**
   * Quality gained while a peer is a recent fetch-source — ⅛ a failure, ≤ {@link #DELIVER_WEIGHT}
   * (so first-to-deliver still dominates fetch contribution, and the two together stay below one
   * failure).
   */
  public static final double FETCH_WEIGHT = 0.125;

  /** How long a delivery/fetch keeps its bonus before lapsing to neutral (90 s). */
  public static final long DELIVER_WINDOW_NANOS = 90_000_000_000L;

  /**
   * Size past which lapsed delivery/fetch stamps are pruned — bounds memory against churned peers.
   */
  private static final int MAX_SERVED_ENTRIES = 1024;

  private final Map<PeerAddress, Integer> failures = new ConcurrentHashMap<>();
  private final Set<PeerAddress> tepid = ConcurrentHashMap.newKeySet();
  private final Map<PeerAddress, Long> lastServedNanos = new ConcurrentHashMap<>();
  private final Map<PeerAddress, Long> lastFetchedNanos = new ConcurrentHashMap<>();

  public void recordFailure(PeerAddress peer) {
    failures.merge(peer, 1, Integer::sum);
  }

  public void clearFailures(PeerAddress peer) {
    failures.remove(peer);
  }

  public int failures(PeerAddress peer) {
    return failures.getOrDefault(peer, 0);
  }

  public void markTepid(PeerAddress peer) {
    tepid.add(peer);
  }

  public void clearTepid(PeerAddress peer) {
    tepid.remove(peer);
  }

  /** Record that {@code peer} just delivered a fresh tip/block — a decaying quality bonus. */
  public void markServed(PeerAddress peer) {
    long now = System.nanoTime();
    lastServedNanos.put(peer, now);
    pruneLapsed(lastServedNanos, now);
  }

  /**
   * Record that {@code blocks} adopted blocks were just {@code BlockFetch}'d from {@code peer} — a
   * decaying fetch-recency bonus ({@code fetchynessBlocks}) mirroring {@link #markServed}. A
   * non-positive {@code blocks} records nothing (no real fetch happened): the count gates the
   * recency stamp; the bonus itself is the flat {@link #FETCH_WEIGHT} while within the window.
   */
  public void markFetched(PeerAddress peer, int blocks) {
    if (blocks <= 0) {
      return; // no blocks fetched ⇒ no contribution to record
    }
    long now = System.nanoTime();
    lastFetchedNanos.put(peer, now);
    pruneLapsed(lastFetchedNanos, now);
  }

  /**
   * Bound memory: once a recency map grows past the cap, drop stamps whose bonus has already lapsed
   * (they no longer affect quality) — so a long churn of distinct peers cannot accumulate.
   */
  private static void pruneLapsed(Map<PeerAddress, Long> stamps, long now) {
    if (stamps.size() > MAX_SERVED_ENTRIES) {
      stamps.entrySet().removeIf(e -> now - e.getValue() >= DELIVER_WINDOW_NANOS);
    }
  }

  @Override
  public double quality(PeerAddress peer) {
    return qualityAt(peer, System.nanoTime());
  }

  /** Quality at an explicit {@code nowNanos} — the decay seam (package-private for tests). */
  double qualityAt(PeerAddress peer, long nowNanos) {
    double q =
        -FAIL_WEIGHT * failures.getOrDefault(peer, 0) - (tepid.contains(peer) ? TEPID_WEIGHT : 0);
    Long served = lastServedNanos.get(peer);
    if (served != null && nowNanos - served < DELIVER_WINDOW_NANOS) {
      q += DELIVER_WEIGHT; // a recent deliverer ranks above an equal-but-quiet peer
    }
    Long fetched = lastFetchedNanos.get(peer);
    if (fetched != null && nowNanos - fetched < DELIVER_WINDOW_NANOS) {
      q += FETCH_WEIGHT; // a recent fetch-source contributed blocks we adopted
    }
    return q;
  }
}
