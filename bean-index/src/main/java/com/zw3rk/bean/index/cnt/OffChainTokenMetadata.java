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
package com.zw3rk.bean.index.cnt;

import java.util.Optional;
import java.util.OptionalInt;

/**
 * An off-chain <b>CIP-26</b> token-registry entry for a native asset (the Cardano Token Registry
 * shape: {@code subject}, {@code name}, {@code description}, {@code ticker}, {@code decimals},
 * {@code url}, {@code logo}). This is the <em>off-chain</em> enrichment layer — the fields a
 * fungible token advertises in the GitHub {@code cardano-foundation/cardano-token-registry} that
 * are not (or not always) on-chain: a human ticker, the decimal-place count for display, and a
 * base64 PNG logo.
 *
 * <p>This record is the value type of the {@link OffChainTokenMetadataSource} seam. bean-index
 * ships <b>no</b> network-backed source (the deterministic, on-chain CIP-25/68 path is the
 * deliverable); a deployment that wants off-chain enrichment supplies its own source (e.g. a
 * periodically-synced mirror of the registry) without any change to the reshaper. All fields are
 * optional — an entry may carry only a ticker + decimals, or only a logo.
 *
 * @see <a href="https://cips.cardano.org/cip/CIP-26">CIP-26</a>
 */
public record OffChainTokenMetadata(
    String name, String ticker, String description, Integer decimals, String url, String logo) {

  public Optional<String> nameOpt() {
    return Optional.ofNullable(name);
  }

  public Optional<String> tickerOpt() {
    return Optional.ofNullable(ticker);
  }

  public Optional<String> descriptionOpt() {
    return Optional.ofNullable(description);
  }

  public OptionalInt decimalsOpt() {
    return decimals == null ? OptionalInt.empty() : OptionalInt.of(decimals);
  }

  public Optional<String> urlOpt() {
    return Optional.ofNullable(url);
  }

  public Optional<String> logoOpt() {
    return Optional.ofNullable(logo);
  }
}
