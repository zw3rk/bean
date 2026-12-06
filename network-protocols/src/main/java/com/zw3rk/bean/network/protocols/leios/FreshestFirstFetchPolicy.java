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
package com.zw3rk.bean.network.protocols.leios;

import java.util.Arrays;
import java.util.Collection;
import java.util.Optional;

/**
 * The Leios <b>freshest-first</b> fetch policy (CIP-0164 §7; M8.5): among the outstanding {@link
 * LeiosFetch} offers from a peer, prefer the <em>youngest</em> (highest slot) — stale EBs become
 * irrelevant once their reference window passes, so newer data is fetched first to meet the timing
 * bounds.
 *
 * <p>{@link #pickFreshestAvoidingStorm} adds the storm-aware hybrid: during a non-malicious
 * "protocol storm" (a dense VRF-clustered burst of offers) plain freshest-first can prematurely
 * abandon a valid-but-slightly-late EB, so when a burst is detected it prefers the freshest offer
 * announced <em>just before</em> the burst. Pure, freeze-independent decision logic; the burst
 * heuristic's thresholds are PIN-AT-BUILD / tunable.
 */
public final class FreshestFirstFetchPolicy {

  private FreshestFirstFetchPolicy() {}

  /** An outstanding fetch offer: the EB's slot, hash, and byte size. */
  public record Offer(long slot, byte[] ebHash, long ebSize) {
    public Offer {
      ebHash = ebHash.clone();
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] ebHash() {
      return ebHash;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Offer x
          && x.slot == slot
          && x.ebSize == ebSize
          && Arrays.equals(x.ebHash, ebHash);
    }

    @Override
    public int hashCode() {
      return 31 * (31 * Long.hashCode(slot) + Long.hashCode(ebSize)) + Arrays.hashCode(ebHash);
    }
  }

  /** The freshest (highest-slot) offer, ties broken by EB hash (unsigned) for determinism. */
  public static Optional<Offer> pickFreshest(Collection<Offer> offers) {
    Offer best = null;
    for (Offer o : offers) {
      if (best == null || isFresher(o, best)) {
        best = o;
      }
    }
    return Optional.ofNullable(best);
  }

  /**
   * Freshest-first, but if the top of the set is a "storm" — at least {@code stormCount} offers
   * whose slots all fall within {@code stormSpan} slots of the freshest — prefer the freshest offer
   * that sits <em>below</em> the storm window (the last pre-storm EB), falling back to plain
   * freshest when there is none.
   */
  public static Optional<Offer> pickFreshestAvoidingStorm(
      Collection<Offer> offers, long stormSpan, int stormCount) {
    Optional<Offer> freshest = pickFreshest(offers);
    if (freshest.isEmpty()) {
      return freshest;
    }
    long top = freshest.get().slot();
    // CN38: slots are unsigned 64-bit wire words; compare them as such (a slot >= 2^63 is a
    // negative Java long). A span longer than the top slot floors at 0, as the signed form did.
    long stormFloor = Long.compareUnsigned(top, stormSpan) >= 0 ? top - stormSpan : 0L;
    int inStorm = 0;
    Offer bestBelow = null;
    for (Offer o : offers) {
      if (Long.compareUnsigned(o.slot(), stormFloor) >= 0) {
        inStorm++;
      } else if (bestBelow == null || isFresher(o, bestBelow)) {
        bestBelow = o;
      }
    }
    if (inStorm >= stormCount && bestBelow != null) {
      return Optional.of(bestBelow);
    }
    return freshest;
  }

  private static boolean isFresher(Offer a, Offer b) {
    if (a.slot() != b.slot()) {
      return Long.compareUnsigned(a.slot(), b.slot()) > 0;
    }
    return Arrays.compareUnsigned(a.ebHash(), b.ebHash()) > 0;
  }
}
