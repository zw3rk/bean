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
package com.zw3rk.bean.index.dex;

import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.util.Optional;

/**
 * Per-DEX <b>identification</b> (ADR-0028): recognise a pool / order UTxO and extract the pool id —
 * the first, version-specific step before any datum decoding (the pool/order datum decoders are
 * layered on top, per {@code lode/plan/bean-cnt-dex-analytics.md} P1.T1.2 / P2.T2.1). Each DEX
 * version implements this its own way (e.g. Minswap V1 carries the pool id in its pool-NFT asset
 * name, while V2 marks pools with a shared {@code MSP} NFT and puts the pool id on the LP token),
 * so the registry is a list of these rather than one switch. Pure + stateless.
 */
public interface DexDef {

  Dex dex();

  default String displayName() {
    return dex().displayName();
  }

  /**
   * If {@code value} is a pool UTxO of this DEX, its pool id as lowercase hex (the per-pool
   * identifier — the pool-NFT/LP asset name); otherwise empty. Robust identification is by the
   * pool's identity NFT in the value, not by address (stake parts vary across pools).
   */
  Optional<String> poolIdOf(MultiAsset value);

  /** Whether {@code address} is one of this DEX's order/batcher script addresses. */
  boolean isOrderAddress(byte[] address);
}
