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

import java.math.BigInteger;
import java.util.Comparator;
import java.util.Map;
import java.util.NavigableMap;
import java.util.TreeMap;

/**
 * A bundle of native-asset quantities keyed by {@link AssetId}. An empty bundle means ada-only.
 * Quantities are exact {@link BigInteger}s: an output's {@code positive_coin} spans the full
 * unsigned 64-bit range (up to 2^64-1) and conservation sums many of them, so a signed {@code long}
 * would overflow and silently corrupt the check; a transaction's mint field may be negative (a
 * burn). This mirrors the reference's arbitrary-precision {@code Cardano.Ledger.Mary.Value}.
 *
 * <p>For value conservation the validator folds bundles into a single net map with {@link
 * #addInto}; see {@link LedgerValidator}.
 */
public record MultiAsset(Map<AssetId, BigInteger> quantities) {

  /**
   * Snapshots {@code quantities} into an unmodifiable copy, so the bundle is a true immutable value
   * and {@link #quantities()} cannot be used to mutate it. The encoders re-sort by their own
   * comparator, so the (unordered) copy's iteration order is irrelevant.
   */
  public MultiAsset {
    long started = ValidationCostProbe.startTimer();
    try {
      quantities = Map.copyOf(quantities);
    } finally {
      ValidationCostProbe.endTimer(ValidationCostProbe.Work.ASSET_COPY, started);
    }
  }

  public static final MultiAsset EMPTY = new MultiAsset(Map.of());

  /**
   * Copy {@code quantities} exactly like the compact constructor, but single-asset bundles skip the
   * throwaway copy: {@code Map.of} is already immutable, so the constructor's {@code Map.copyOf}
   * hands it back as-is (zero copy). The common one-policy/one-asset output therefore allocates a
   * single immutable singleton instead of a working map plus its copy; every other size folds to
   * the constructor unchanged.
   */
  static MultiAsset copyOf(Map<AssetId, BigInteger> quantities) {
    if (quantities.isEmpty()) {
      return EMPTY;
    }
    if (quantities.size() == 1) {
      Map.Entry<AssetId, BigInteger> single = quantities.entrySet().iterator().next();
      return new MultiAsset(Map.of(single.getKey(), single.getValue()));
    }
    return new MultiAsset(quantities);
  }

  public boolean isEmpty() {
    return quantities.isEmpty();
  }

  /**
   * Add {@code sign * quantity} of each asset in this bundle into {@code accumulator}. This is a
   * deliberate, value-conservation fold that mutates the caller-supplied {@code accumulator} (not
   * this bundle, which is immutable) — the hot path that nets many bundles into one map.
   */
  public void addInto(Map<AssetId, BigInteger> accumulator, int sign) {
    for (Map.Entry<AssetId, BigInteger> entry : quantities.entrySet()) {
      BigInteger q = entry.getValue();
      accumulator.compute(
          entry.getKey(),
          (k, prior) ->
              prior == null
                  ? (sign < 0 ? q.negate() : q)
                  : (sign < 0 ? prior.subtract(q) : prior.add(q)));
    }
  }

  /**
   * Regroup the flat {@code (policyId, assetName) -> quantity} map into the nested {@code policyId
   * -> (assetName -> quantity)} form the wire/Plutus encoders need, with both levels ordered by
   * {@code order}. The single grouping primitive the three encoders share — they vary only by the
   * comparator (CBOR length-first canonical, Haskell {@code Ord} lexicographic, or Plutus consensus
   * order), so the ordering is now an explicit argument rather than three copy-pasted regroupings.
   */
  public NavigableMap<byte[], NavigableMap<byte[], BigInteger>> grouped(Comparator<byte[]> order) {
    NavigableMap<byte[], NavigableMap<byte[], BigInteger>> byPolicy = new TreeMap<>(order);
    quantities.forEach(
        (id, amount) ->
            byPolicy
                .computeIfAbsent(id.policyId(), p -> new TreeMap<>(order))
                .put(id.assetName(), amount));
    return byPolicy;
  }

  /**
   * {@link #grouped} without the per-asset defensive copies: the nested maps borrow the {@code
   * AssetId} component arrays. The keys stay valid as long as this {@code MultiAsset} (which
   * retains the ids) is alive and are never mutated through the returned maps.
   */
  NavigableMap<byte[], NavigableMap<byte[], BigInteger>> groupedReadOnly(Comparator<byte[]> order) {
    NavigableMap<byte[], NavigableMap<byte[], BigInteger>> out = new TreeMap<>(order);
    for (Map.Entry<AssetId, BigInteger> e : quantities.entrySet()) {
      AssetId id = e.getKey();
      out.computeIfAbsent(id.policyIdReadOnly(), k -> new TreeMap<>(order))
          .put(id.assetNameReadOnly(), e.getValue());
    }
    return out;
  }
}
