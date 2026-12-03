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

import java.nio.ByteBuffer;
import java.util.HashSet;
import java.util.NavigableMap;
import java.util.Set;
import java.util.TreeMap;

/**
 * Detects Endorser-Block <b>equivocation</b> (CIP-0164 §8; M8.1/M8.5): a producer that diffuses two
 * different EBs for the same slot to split the committee vote. After the {@code 3·L_hdr} detection
 * window, peers that have seen ≥2 distinct EB hashes for one slot classify it as equivocated, and
 * the relay <b>must refuse to further diffuse</b> EBs for that slot — insulating the honest network
 * from the split.
 *
 * <p>Callers must supply authenticated evidence for a single issuer; unauthenticated body hashes
 * or announcements are not evidence. Separate instances are required for distinct issuers.
 *
 * <p>This tracks the EB hashes seen per slot and answers "is this slot equivocated?" / "should I
 * relay this EB?". <b>Mutable, confined</b>: mutable state is permitted only when it stays confined
 * to one owner, so this type is not thread-safe and callers must guard it externally. Pure,
 * freeze-independent.
 */
public final class LeiosEquivocationGuard {

  /**
   * Default retention window: how many of the most recent slots stay tracked. Slots announce at
   * most one EB each, so this caps memory at ~{@code MAX_RETAINED_SLOTS} small hash sets; older
   * slots age out of both equivocation detection and relay refusal. T143: the map was previously
   * unbounded and grew with every announced slot for the node's whole life.
   */
  public static final int MAX_RETAINED_SLOTS = 4096;

  /** Distinct EB hashes remembered per slot; two already mean equivocation (ZD151). */
  public static final int MAX_HASHES_PER_SLOT = 16;

  /** slot → distinct EB hashes seen for that slot, oldest slot first. */
  private final NavigableMap<Long, Set<ByteBuffer>> seenBySlot = new TreeMap<>();

  /** How many of the most recent slots stay tracked (see {@link #MAX_RETAINED_SLOTS}). */
  private final int maxRetainedSlots;

  /** A guard with the default retention window ({@link #MAX_RETAINED_SLOTS}). */
  public LeiosEquivocationGuard() {
    this(MAX_RETAINED_SLOTS);
  }

  /**
   * A guard retaining at most {@code maxRetainedSlots} of the most recent slots; older slots are
   * evicted (oldest first) as newer ones arrive, so equivocation detection only spans the window.
   */
  public LeiosEquivocationGuard(int maxRetainedSlots) {
    if (maxRetainedSlots <= 0) {
      throw new IllegalArgumentException(
          "maxRetainedSlots must be positive, got " + maxRetainedSlots);
    }
    this.maxRetainedSlots = maxRetainedSlots;
  }

  /**
   * Record that {@code ebHash} was observed for {@code slot}; returns {@code true} iff the slot is
   * now equivocated (≥2 distinct EB hashes). Observing the same hash again is idempotent. Slots
   * older than the retention window are evicted (oldest first) to keep the map bounded.
   */
  public boolean observe(long slot, byte[] ebHash) {
    Set<ByteBuffer> hashes = seenBySlot.computeIfAbsent(slot, k -> new HashSet<>());
    // ZD151: past this many the slot is long since equivocated; storing more only lets a peer
    // grow one entry without bound.
    if (hashes.size() < MAX_HASHES_PER_SLOT) {
      hashes.add(ByteBuffer.wrap(ebHash.clone()));
    }
    while (seenBySlot.size() > maxRetainedSlots) {
      // Evict the oldest slot OTHER than the one just recorded: slot-ordered eviction used to
      // drop an old slot's evidence inside the very call that recorded it.
      Long oldest = seenBySlot.firstKey();
      if (oldest == slot) {
        oldest = seenBySlot.higherKey(slot);
      }
      seenBySlot.remove(oldest);
    }
    return hashes.size() >= 2;
  }

  /** How many slots are currently retained (never above the configured cap). */
  public int retainedSlotCount() {
    return seenBySlot.size();
  }

  /** Whether the slot is known to be equivocated (≥2 distinct EBs seen). */
  public boolean isEquivocated(long slot) {
    Set<ByteBuffer> hashes = seenBySlot.get(slot);
    return hashes != null && hashes.size() >= 2;
  }

  /**
   * Whether an EB should be diffused: record it, then refuse if its slot is equivocated. Mirrors
   * the relay rule "do not diffuse EBs equivocated twice or more".
   */
  public boolean shouldDiffuse(long slot, byte[] ebHash) {
    observe(slot, ebHash);
    return !isEquivocated(slot);
  }

  /** Number of distinct EB hashes seen for a slot (0 if none). */
  public int distinctEbCount(long slot) {
    Set<ByteBuffer> hashes = seenBySlot.get(slot);
    return hashes == null ? 0 : hashes.size();
  }
}
