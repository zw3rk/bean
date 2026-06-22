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
package com.zw3rk.bean.index.leios;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * A <b>normalized</b> endorser-block (EB) index record — the demo wire ({@code EndorserBlock} /
 * {@code DemoLeiosFetch.Block} / {@code DemoPoint}) has been stripped away by {@link
 * LeiosWireAdapter}, so the index and its queries never touch a {@code DemoLeios*} type. When the
 * CIP-0164 wire freezes, only the adapter changes; this record stays put (plan §1, §7).
 *
 * <p>Fields:
 *
 * <ul>
 *   <li>{@code ebHash} — the 32-byte Blake2b-256 EB id (the stable index key; the {@code DemoPoint}
 *       hash).
 *   <li>{@code slot} — the EB's voting-round slot.
 *   <li>{@code refCount} — number of transaction references the EB carries.
 *   <li>{@code totalTxBytes} — the summed byte size of the referenced transactions ({@code S_EB-tx}
 *       contribution).
 *   <li>{@code firstSeenSlot} — the EB's slot at first observation (so a re-delivery of the same EB
 *       hash does not move it; dedupe is by {@code ebHash}). On the prototype this equals {@code
 *       slot}, but the field is kept distinct so a future first-seen wall-clock/slot can diverge
 *       from the EB's own slot.
 * </ul>
 */
public record EbRecord(
    byte[] ebHash, long slot, int refCount, long totalTxBytes, long firstSeenSlot) {

  /** Defensively copies the hash and validates the counts (CLAUDE.md byte[]-copy rule). */
  public EbRecord {
    ebHash = ebHash.clone();
    if (refCount < 0) {
      throw new IllegalArgumentException("refCount must be non-negative: " + refCount);
    }
    if (totalTxBytes < 0) {
      throw new IllegalArgumentException("totalTxBytes must be non-negative: " + totalTxBytes);
    }
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] ebHash() {
    return ebHash;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof EbRecord r
        && r.slot == slot
        && r.refCount == refCount
        && r.totalTxBytes == totalTxBytes
        && r.firstSeenSlot == firstSeenSlot
        && Arrays.equals(r.ebHash, ebHash);
  }

  @Override
  public int hashCode() {
    int h = Long.hashCode(slot);
    h = 31 * h + refCount;
    h = 31 * h + Long.hashCode(totalTxBytes);
    h = 31 * h + Long.hashCode(firstSeenSlot);
    return 31 * h + Arrays.hashCode(ebHash);
  }

  @Override
  public String toString() {
    return "EbRecord(eb="
        + HexFormat.of().formatHex(ebHash)
        + ", slot="
        + slot
        + ", refs="
        + refCount
        + ", txBytes="
        + totalTxBytes
        + ", firstSeen="
        + firstSeenSlot
        + ")";
  }
}
