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
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * Wraps a peer sampler so the follow set is <b>sticky</b>: most peers persist across reconciles
 * instead of the whole set being re-rolled each cycle. The full re-roll maximised eclipse
 * resistance but kept the peer set perpetually cold — a freshly-connected peer is not yet "hot"
 * (promoted to actively pull our chain), so at the moment we forge a block there were few hot peers
 * to diffuse it to. The orphan RCA (#60) saw a forged block get 0 pulls and lose a height race for
 * exactly this reason.
 *
 * <p>Each cycle it retains the most-recently-held {@code (1 − churnFraction)} of the set and tops
 * up the rest from a fresh sample. Retaining the <em>most recent</em> (dropping the oldest) bounds
 * how long any single peer — including one that has since died — lingers to ~{@code
 * 1/churnFraction} cycles, while giving the bulk of the set the multi-cycle stability that lets
 * peers become hot. Some churn remains for eclipse resistance and to pick up newly-registered
 * relays.
 */
public final class StickyPeers {

  private StickyPeers() {}

  /**
   * @param base the underlying (re-rolling) sampler
   * @param target the desired follow-set size
   * @param churnFraction fraction of the set replaced each cycle (0 = fully sticky, 1 = full
   *     re-roll, i.e. the prior behaviour)
   */
  public static Supplier<List<String>> wrap(
      Supplier<List<String>> base, int target, double churnFraction) {
    double frac = Math.max(0.0, Math.min(1.0, churnFraction));
    AtomicReference<List<String>> prev = new AtomicReference<>(List.of());
    return () -> {
      List<String> fresh = base.get();
      List<String> previous = prev.get();
      LinkedHashSet<String> result = new LinkedHashSet<>();
      if (!previous.isEmpty()) {
        int keep = Math.max(0, (int) Math.round(target * (1.0 - frac)));
        int from =
            Math.max(0, previous.size() - keep); // retain the most recent `keep`, drop oldest
        for (int i = from; i < previous.size(); i++) {
          result.add(previous.get(i));
        }
      }
      for (String p : fresh) { // top up to `target` with fresh peers (new blood at the tail)
        if (result.size() >= target) {
          break;
        }
        result.add(p);
      }
      List<String> out = new ArrayList<>(result);
      prev.set(out);
      return out;
    };
  }
}
