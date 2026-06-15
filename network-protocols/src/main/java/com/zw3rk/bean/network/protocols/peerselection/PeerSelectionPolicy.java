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
 * How the governor picks <em>which</em> peers to promote/demote/forget when more candidates are
 * available than the count it needs. Mirrors the {@code policyPick*} functions
 * (ouroboros-network@1671947b, {@code Diffusion/Policies.hs}).
 *
 * <p>Production picks are weighted-random: hot-demote drops the worst by peer metrics ({@code
 * upstreamyness + fetchynessBlocks}); warm-demote favours tepid peers (×2); forget favours peers
 * with more connection failures. Those weightings (which need peer metrics + a clock) are a layered
 * refinement; {@link #deterministic()} gives a stable, total-order pick so the governor's
 * count/transition logic is testable without RNG flakiness.
 */
public interface PeerSelectionPolicy {

  /** Choose up to {@code count} peers from {@code candidates}. */
  Set<PeerAddress> pick(Set<PeerAddress> candidates, int count);

  /**
   * A deterministic policy: pick the first {@code count} peers in a stable total order (IPv4 before
   * IPv6, then by address words, then port). Order-stable ⇒ reproducible tests.
   */
  static PeerSelectionPolicy deterministic() {
    return (candidates, count) -> {
      if (count <= 0 || candidates.isEmpty()) {
        return Set.of();
      }
      List<PeerAddress> sorted = candidates.stream().sorted(STABLE_ORDER).limit(count).toList();
      return new LinkedHashSet<>(sorted);
    };
  }

  /**
   * A stable total order over peer addresses (IPv4 &lt; IPv6, then by address words, then port).
   */
  Comparator<PeerAddress> STABLE_ORDER = Comparator.comparing(PeerSelectionPolicy::sortKey);

  /**
   * A fixed-width string key whose lexicographic order matches the intended numeric order: a kind
   * tag (0=IPv4, 1=IPv6), the four 32-bit address words (IPv4's single word last), then the port —
   * all zero-padded hex, so string comparison equals field-by-field numeric comparison.
   */
  private static String sortKey(PeerAddress p) {
    long[] w =
        switch (p) {
          case PeerAddress.Ipv4 v4 -> new long[] {0, 0, 0, v4.addr()};
          case PeerAddress.Ipv6 v6 -> new long[] {v6.w1(), v6.w2(), v6.w3(), v6.w4()};
        };
    int kind = p instanceof PeerAddress.Ipv4 ? 0 : 1;
    return String.format("%d-%08x%08x%08x%08x-%04x", kind, w[0], w[1], w[2], w[3], p.port());
  }
}
