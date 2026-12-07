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
package com.zw3rk.bean.ledger.conway;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * A point on the chain as the ledger identifies it: a slot and the block's header hash. This is the
 * ledger-layer counterpart of the network {@code Point}; the node maps between them so {@code
 * ledger-conway} need not depend on the networking modules.
 */
public record LedgerPoint(long slot, byte[] hash) {

  /**
   * HC21: Origin, the point before the first block, as a past-point acquire names it ({@code
   * SpecificPoint []}, and {@code ImmutableTip} while the immutable tip is still Origin). Its slot,
   * {@code -1}, is below every block's, as upstream orders {@code Origin < At slot}. Only the
   * past-point pins of a from-genesis boot use it (the ledger journal's anchor, the governance
   * point-state anchor, the UTxO pin of the genesis UTxO); nothing folds or stores it.
   */
  public static final LedgerPoint ORIGIN = new LedgerPoint(-1, new byte[0]);

  /**
   * The origin point of a snapshot-less (from-genesis) net: slot 0, all-zero 32-byte hash. The
   * follow and the UTxO start here; unlike {@link #ORIGIN} it is a real, foldable point.
   */
  public static final LedgerPoint GENESIS = new LedgerPoint(0, new byte[32]);

  /**
   * Defensively copies {@code hash} so the value type cannot be mutated through a retained
   * reference; the {@link #hash()} accessor returns the internal array, which must not be mutated.
   */
  public LedgerPoint {
    hash = hash == null ? null : hash.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LedgerPoint p && p.slot == slot && Arrays.equals(p.hash, hash);
  }

  @Override
  public int hashCode() {
    return 31 * Long.hashCode(slot) + Arrays.hashCode(hash);
  }

  @Override
  public String toString() {
    return slot + ":" + (hash == null ? "null" : HexFormat.of().formatHex(hash)); // AD83
  }
}
