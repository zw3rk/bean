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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Detects Endorser-Block <b>equivocation</b> (CIP-0164 §8; M8.1/M8.5): a producer that diffuses two
 * different EBs for the same slot to split the committee vote. After the {@code 3·L_hdr} detection
 * window, peers that have seen ≥2 distinct EB hashes for one slot classify it as equivocated, and
 * the relay <b>must refuse to further diffuse</b> EBs for that slot — insulating the honest network
 * from the split.
 *
 * <p>This tracks the EB hashes seen per slot and answers "is this slot equivocated?" / "should I
 * relay this EB?". <b>Mutable, confined</b>: mutable state is permitted only when it stays
 * confined to one owner, so this type is not thread-safe and callers must guard it externally.
 * Pure, freeze-independent.
 */
public final class LeiosEquivocationGuard {

  /** slot → distinct EB hashes seen for that slot. */
  private final Map<Long, Set<ByteBuffer>> seenBySlot = new HashMap<>();

  /**
   * Record that {@code ebHash} was observed for {@code slot}; returns {@code true} iff the slot is
   * now equivocated (≥2 distinct EB hashes). Observing the same hash again is idempotent.
   */
  public boolean observe(long slot, byte[] ebHash) {
    Set<ByteBuffer> hashes = seenBySlot.computeIfAbsent(slot, k -> new HashSet<>());
    hashes.add(ByteBuffer.wrap(ebHash.clone()));
    return hashes.size() >= 2;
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
