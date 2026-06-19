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
import java.util.Optional;

/**
 * A per-protocol DEX adapter (ADR-0011, Tier&nbsp;3). There is no shared on-chain pool standard, so
 * each {@code (protocol, version)} — Minswap V1/V2, SundaeSwap V3, WingRiders, … — gets its own
 * adapter: it recognises its pool UTxOs (by script address + identifying token) and decodes their
 * reserves (from the UTxO value and/or its datum) into a {@link DexPool}. The adapter registry
 * keys these by protocol; production adapters supply the live script addresses + datum schema from
 * each contract repo (the in-repo {@link ConstantProductAdapter} is the worked reserves-in-value
 * shape that most ADA/token pools follow).
 */
public interface PoolAdapter {

  /** The protocol+version this adapter decodes (e.g. {@code "minswap-v2"}). */
  String protocol();

  /** True if {@code utxo} is one of this protocol's pool UTxOs. */
  boolean isPool(Match utxo);

  /** Decode the pool's reserves, or empty if {@code utxo} is not a (well-formed) pool of this kind. */
  Optional<DexPool> decode(Match utxo);
}
