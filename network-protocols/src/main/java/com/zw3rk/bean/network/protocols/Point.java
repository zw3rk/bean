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
package com.zw3rk.bean.network.protocols;

import java.util.Arrays;
import java.util.HexFormat;

/**
 * A point on the chain: either the origin ({@code []}) or a concrete
 * {@code [slotNo, headerHash]}. Shared by ChainSync and BlockFetch. Equality is
 * by content (the hash is compared by value, not array identity).
 */
public record Point(long slotNo, byte[] hash) {

  /** The chain origin (before any block). */
  public static final Point ORIGIN = new Point(-1L, new byte[0]);

  /** Compact constructor: defensive copy of hash, validates sentinel. */
  public Point {
    if (slotNo < 0 && hash.length > 0) {
      throw new IllegalArgumentException("negative slot with non-empty hash is not a valid point");
    }
    hash = hash.clone();
  }

  public static Point at(long slotNo, byte[] hash) {
    return new Point(slotNo, hash);
  }

  public boolean isOrigin() {
    return slotNo < 0;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Point p && p.slotNo == slotNo && Arrays.equals(p.hash, hash);
  }

  @Override
  public int hashCode() {
    return 31 * Long.hashCode(slotNo) + Arrays.hashCode(hash);
  }

  @Override
  public String toString() {
    return isOrigin() ? "Origin" : "Point(slot=" + slotNo + ", hash=" + HexFormat.of().formatHex(hash) + ")";
  }
}
