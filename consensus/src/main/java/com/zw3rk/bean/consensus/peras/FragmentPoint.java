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
package com.zw3rk.bean.consensus.peras;

import java.util.Arrays;
import java.util.Objects;

/**
 * One block's selection-relevant identity: its {@code (slot, headerHash32)} point plus its {@code
 * blockNo}. The minimal projection of a header that Peras weighted selection needs (boost lookup
 * keys on the point; total weight adds the block number) — the Bean analogue of upstream {@code
 * RealPoint} + {@code BlockNo} on a fragment element.
 *
 * @param slot the block's slot (raw unsigned long)
 * @param hash the 32-byte header hash (defensively copied)
 * @param blockNo the block's number along its chain
 */
public record FragmentPoint(long slot, byte[] hash, long blockNo) {

  public FragmentPoint {
    Objects.requireNonNull(hash, "hash");
    if (hash.length != 32) {
      throw new IllegalArgumentException("FragmentPoint hash must be 32 bytes, got " + hash.length);
    }
    hash = hash.clone();
  }

  @Override
  public byte[] hash() {
    return hash.clone();
  }

  /** The Peras boosted-block point for this block (for {@link PerasWeightSnapshot} lookups). */
  public PerasBoostedBlock.Point boostedPoint() {
    return new PerasBoostedBlock.Point(slot, hash);
  }

  /** Identity equality on {@code (slot, hash)} — the same block, regardless of claimed blockNo. */
  public boolean sameBlockAs(FragmentPoint other) {
    return other != null && slot == other.slot && Arrays.equals(hash, other.hash);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof FragmentPoint that
        && slot == that.slot
        && blockNo == that.blockNo
        && Arrays.equals(hash, that.hash);
  }

  @Override
  public int hashCode() {
    return Objects.hash(slot, blockNo, Arrays.hashCode(hash));
  }
}
