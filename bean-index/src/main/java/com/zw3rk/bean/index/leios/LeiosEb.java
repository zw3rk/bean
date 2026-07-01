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

/**
 * Normalized endorser-block record. Wire-specific Leios/CIP-0164 types stop at an adapter; this is
 * the stable storage/query shape used by the index.
 */
public record LeiosEb(
    byte[] ebHash,
    long slot,
    long firstSeenSlot,
    int txRefCount,
    long totalTxBytes,
    byte[] rawBytes)
    implements Comparable<LeiosEb> {

  public LeiosEb {
    ebHash = LeiosBytes.copyHash32(ebHash, "ebHash");
    rawBytes = LeiosBytes.copy(rawBytes, "rawBytes");
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative: " + slot);
    }
    if (firstSeenSlot < 0) {
      throw new IllegalArgumentException("firstSeenSlot must be non-negative: " + firstSeenSlot);
    }
    if (txRefCount < 0) {
      throw new IllegalArgumentException("txRefCount must be non-negative: " + txRefCount);
    }
    if (totalTxBytes < 0) {
      throw new IllegalArgumentException("totalTxBytes must be non-negative: " + totalTxBytes);
    }
  }

  @Override
  public byte[] ebHash() {
    return ebHash.clone();
  }

  @Override
  public byte[] rawBytes() {
    return rawBytes.clone();
  }

  @Override
  public int compareTo(LeiosEb other) {
    int bySlot = Long.compare(slot, other.slot);
    return bySlot != 0 ? bySlot : LeiosBytes.compare(ebHash, other.ebHash);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosEb other
        && slot == other.slot
        && firstSeenSlot == other.firstSeenSlot
        && txRefCount == other.txRefCount
        && totalTxBytes == other.totalTxBytes
        && Arrays.equals(ebHash, other.ebHash)
        && Arrays.equals(rawBytes, other.rawBytes);
  }

  @Override
  public int hashCode() {
    int h = Long.hashCode(slot);
    h = 31 * h + Long.hashCode(firstSeenSlot);
    h = 31 * h + txRefCount;
    h = 31 * h + Long.hashCode(totalTxBytes);
    h = 31 * h + Arrays.hashCode(ebHash);
    return 31 * h + Arrays.hashCode(rawBytes);
  }

  @Override
  public String toString() {
    return "LeiosEb[hash="
        + LeiosBytes.hex(ebHash)
        + ", slot="
        + slot
        + ", txRefCount="
        + txRefCount
        + "]";
  }
}
