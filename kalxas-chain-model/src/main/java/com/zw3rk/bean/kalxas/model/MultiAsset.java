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
package com.zw3rk.bean.kalxas.model;

import java.math.BigInteger;
import java.util.Map;

/**
 * Kalxas's immutable bundle of native-asset quantities.
 *
 * <p>Quantities are arbitrary-precision and may be negative where a projection represents mint or
 * burn deltas. Construction snapshots the map with {@link Map#copyOf(Map)}.
 */
public record MultiAsset(Map<AssetId, BigInteger> quantities) {

  public MultiAsset {
    quantities = Map.copyOf(quantities);
  }

  /** The shared ada-only value. */
  public static final MultiAsset EMPTY = new MultiAsset(Map.of());

  public boolean isEmpty() {
    return quantities.isEmpty();
  }
}
