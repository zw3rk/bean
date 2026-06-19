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
package com.zw3rk.bean.index.defi;

import com.zw3rk.bean.index.Match;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The DEX adapter registry (ADR-0011, Tier&nbsp;3): a list of per-protocol {@link PoolAdapter}s,
 * tried in registration order. {@link #price} decodes a single pool UTxO; {@link #pools} scans a
 * set of candidate UTxOs (e.g. the unspent matches at the configured pool addresses) into priced
 * pools. New protocols are added by registering their adapter — the index core is unchanged.
 */
public final class AdapterRegistry {

  private final List<PoolAdapter> adapters = new ArrayList<>();

  public AdapterRegistry register(PoolAdapter adapter) {
    adapters.add(Objects.requireNonNull(adapter, "adapter"));
    return this;
  }

  /** Decode {@code utxo} with the first adapter that recognises it, if any. */
  public Optional<DexPool> price(Match utxo) {
    for (PoolAdapter adapter : adapters) {
      if (adapter.isPool(utxo)) {
        Optional<DexPool> pool = adapter.decode(utxo);
        if (pool.isPresent()) {
          return pool;
        }
      }
    }
    return Optional.empty();
  }

  /** Every candidate UTxO that decodes to a pool, priced. */
  public List<DexPool> pools(Iterable<Match> candidates) {
    List<DexPool> out = new ArrayList<>();
    for (Match m : candidates) {
      price(m).ifPresent(out::add);
    }
    return out;
  }
}
