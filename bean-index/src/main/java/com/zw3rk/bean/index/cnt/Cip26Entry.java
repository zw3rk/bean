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

import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * One off-chain Cardano Token Registry (CIP-26) entry (ADR-0011, Tier&nbsp;1.5 CNT) — the
 * human-facing metadata a registry contributes for an asset: {@code ticker}, {@code decimals},
 * {@code name}, {@code description}, {@code url}, and a base64 PNG {@code logo}. The {@code subject}
 * is the base16 {@code policyId ‖ assetName}. This is the off-chain overlay layered <em>over</em>
 * the on-chain CIP-25/CIP-68 metadata (notably {@code decimals}, which the ledger has no concept
 * of — default 0 without a registry/CIP-68 source).
 *
 * @see <a href="https://cips.cardano.org/cip/CIP-26">CIP-26</a>
 */
public record Cip26Entry(
    String subject,
    String name,
    String ticker,
    Integer decimals,
    String url,
    String description,
    String logoBase64) {

  public Cip26Entry {
    Objects.requireNonNull(subject, "subject");
  }

  public Optional<String> nameOpt() {
    return Optional.ofNullable(name);
  }

  public Optional<String> tickerOpt() {
    return Optional.ofNullable(ticker);
  }

  public OptionalInt decimalsOpt() {
    return decimals == null ? OptionalInt.empty() : OptionalInt.of(decimals);
  }
}
