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

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * #131: blend PeerSharing-discovered (unregistered) relays into the ledger-peer follow set.
 *
 * <p>{@code --ledger-peers} only sees relays registered on-chain; hidden/unregistered relays are
 * invisible without gossip. PeerSharing discovers them, but a discovered address is untrusted and
 * unbounded, so we mix only a <b>capped sample</b> ({@code maxShared} audition slots) into the
 * follow set and let the scoreboard ({@code StickyPeers} delivery-rank + {@link PeerHealthMonitor}
 * eviction) keep the fast ones and drop the rest. {@code PeerBanPolicy} (#130) removes any
 * wrong-network ones the wider set may surface, so the audition is safe.
 *
 * <p>Policy: reserve up to {@code maxShared} slots for discovered peers (so newcomers always get
 * auditioned), fill the remainder with ledger peers, never exceed {@code target}, dedup across
 * sources, and — when the ledger set is short — fall back to more discovered peers rather than
 * starve the follow set.
 */
public final class SharedPeerBlend {

  private SharedPeerBlend() {}

  /**
   * Mix {@code discovered} into {@code ledger} for a follow set of at most {@code target} peers,
   * auditioning up to {@code maxShared} discovered newcomers. Order: auditioned discovered first,
   * then ledger, then (only if still short) the remaining discovered. De-duplicated, capped at
   * {@code target}.
   */
  public static List<String> blend(
      List<String> ledger, List<String> discovered, int target, int maxShared) {
    LinkedHashSet<String> out = new LinkedHashSet<>();
    // 1. reserve up to maxShared audition slots for genuinely-new discovered peers.
    int auditionCap = Math.min(maxShared, target);
    for (String p : discovered) {
      if (out.size() >= auditionCap) {
        break;
      }
      if (!ledger.contains(p)) {
        out.add(p);
      }
    }
    // 2. fill the bulk with ledger peers.
    for (String p : ledger) {
      if (out.size() >= target) {
        break;
      }
      out.add(p);
    }
    // 3. ledger was short — don't starve the follow set; top up from the rest of discovered.
    for (String p : discovered) {
      if (out.size() >= target) {
        break;
      }
      out.add(p);
    }
    return new ArrayList<>(out);
  }
}
