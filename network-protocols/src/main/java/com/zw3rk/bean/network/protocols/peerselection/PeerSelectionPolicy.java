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
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * How the governor picks <em>which</em> peers to act on when more candidates are available than the
 * count it needs. Mirrors the {@code policyPick*} functions (ouroboros-network@1671947b, {@code
 * Diffusion/Policies.hs}). The {@link Pick} direction says whether we are adding peers (promotion —
 * take the {@link Pick#BEST}) or removing them (demotion/forget — take the {@link Pick#WORST}).
 *
 * <p>{@link #deterministic()} ignores quality and gives a stable, total-order pick — so the
 * governor's count/transition logic is testable without RNG/metrics. {@link #byQuality} is the
 * metrics-weighted policy: hot-demote drops the worst, forget favours peers with more connection
 * failures, warm-demote favours tepid peers — all via a single {@link PeerMetrics#quality} score
 * (higher = healthier), so BEST/WORST = highest/lowest quality (ties broken by the stable order).
 */
public interface PeerSelectionPolicy {

  /**
   * Whether the action <em>adds</em> peers (take the best) or <em>removes</em> them (take the
   * worst).
   */
  enum Pick {
    /** Adding peers (promotion): prefer the highest-quality candidates. */
    BEST,
    /** Removing peers (demotion / forget): prefer the lowest-quality candidates. */
    WORST
  }

  /**
   * Choose up to {@code count} peers from {@code candidates} for an add ({@code BEST}) or remove
   * ({@code WORST}).
   */
  Set<PeerAddress> pick(Pick which, Set<PeerAddress> candidates, int count);

  /**
   * A deterministic policy: pick the first {@code count} peers in a stable total order (IPv4 before
   * IPv6, then by address words, then port), ignoring {@link Pick}. Order-stable ⇒ reproducible
   * tests, and behaves identically to {@link #byQuality} when all candidates have equal quality.
   */
  static PeerSelectionPolicy deterministic() {
    return (which, candidates, count) -> firstByOrder(candidates, count, STABLE_ORDER);
  }

  /**
   * A metrics-weighted policy: order candidates by {@link PeerMetrics#quality} (ascending for
   * {@link Pick#WORST}, descending for {@link Pick#BEST}), ties broken by the stable order, and
   * take the first {@code count}. With {@link PeerMetrics#NEUTRAL} (no information) it degenerates
   * to {@link #deterministic()}.
   */
  static PeerSelectionPolicy byQuality(PeerMetrics metrics) {
    return (which, candidates, count) -> {
      Comparator<PeerAddress> byQuality = Comparator.comparingDouble(metrics::quality);
      Comparator<PeerAddress> order =
          (which == Pick.WORST ? byQuality : byQuality.reversed()).thenComparing(STABLE_ORDER);
      return firstByOrder(candidates, count, order);
    };
  }

  /** The first {@code count} candidates by {@code order} as an insertion-ordered set. */
  private static Set<PeerAddress> firstByOrder(
      Set<PeerAddress> candidates, int count, Comparator<PeerAddress> order) {
    if (count <= 0 || candidates.isEmpty()) {
      return Set.of();
    }
    List<PeerAddress> sorted = candidates.stream().sorted(order).limit(count).toList();
    return new LinkedHashSet<>(sorted);
  }

  /**
   * A stable total order over peer addresses (IPv4 &lt; IPv6, then by address words, then port).
   */
  Comparator<PeerAddress> STABLE_ORDER = PeerSelectionPolicy::compareStable;

  /**
   * A direct zero-allocation comparison whose order matches the intended numeric order: IPv4 before
   * IPv6, then the four 32-bit address words (IPv4's single word last), then the port. Address
   * words are unsigned 32-bit values held in a {@code long}; all are non-negative, so {@link
   * Long#compare} equals unsigned comparison.
   */
  static int compareStable(PeerAddress a, PeerAddress b) {
    boolean a4 = a instanceof PeerAddress.Ipv4;
    boolean b4 = b instanceof PeerAddress.Ipv4;
    if (a4 != b4) {
      return a4 ? -1 : 1;
    }
    if (a4) {
      PeerAddress.Ipv4 x = (PeerAddress.Ipv4) a;
      PeerAddress.Ipv4 y = (PeerAddress.Ipv4) b;
      int c = Long.compare(x.addr(), y.addr());
      if (c != 0) {
        return c;
      }
    } else {
      PeerAddress.Ipv6 x = (PeerAddress.Ipv6) a;
      PeerAddress.Ipv6 y = (PeerAddress.Ipv6) b;
      int c = Long.compare(x.w1(), y.w1());
      if (c != 0) {
        return c;
      }
      c = Long.compare(x.w2(), y.w2());
      if (c != 0) {
        return c;
      }
      c = Long.compare(x.w3(), y.w3());
      if (c != 0) {
        return c;
      }
      c = Long.compare(x.w4(), y.w4());
      if (c != 0) {
        return c;
      }
    }
    return Integer.compare(a.port(), b.port());
  }
}
