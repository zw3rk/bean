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

import java.util.Map;

/**
 * A bundle of native-asset quantities keyed by {@link AssetId}. An empty bundle
 * means ada-only. Quantities are signed: outputs and UTxO entries hold
 * non-negative amounts, but a transaction's mint field may be negative (a burn).
 *
 * <p>For value conservation the validator folds bundles into a single net map
 * with {@link #addInto}; see {@link LedgerValidator}.
 */
public record MultiAsset(Map<AssetId, Long> quantities) {

  public static final MultiAsset EMPTY = new MultiAsset(Map.of());

  public boolean isEmpty() {
    return quantities.isEmpty();
  }

  /** Add {@code sign * quantity} of each asset in this bundle into {@code accumulator}. */
  public void addInto(Map<AssetId, Long> accumulator, long sign) {
    for (Map.Entry<AssetId, Long> entry : quantities.entrySet()) {
      accumulator.merge(entry.getKey(), sign * entry.getValue(), Long::sum);
    }
  }
}
