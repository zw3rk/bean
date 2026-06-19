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

import java.util.Map;
import java.util.Optional;

/**
 * CIP-68 datum metadata read from a reference NFT's inline datum (ADR-0011, Tier&nbsp;1.5 CNT). The
 * datum is {@code #6.121([metadata, version, extra])}; {@code metadata} is a {@code Data} map of
 * byte-string keys to values. Common fields ({@code name}, {@code image}, {@code mediaType}, {@code
 * description}) are surfaced as UTF-8 strings of their byte values; {@code properties} keeps the full
 * decoded map (UTF-8 key → {@link PlutusData} value) for anything else.
 *
 * <p>Unlike CIP-25, this metadata is <b>mutable</b>: it lives at whichever UTxO currently holds the
 * reference NFT, so it must be re-resolved as that token moves ({@link Cip68#resolve}).
 *
 * @see <a href="https://cips.cardano.org/cip/CIP-68">CIP-68</a>
 */
public record Cip68Metadata(
    long version,
    String name,
    String image,
    String mediaType,
    String description,
    Map<String, PlutusData> properties) {

  public Cip68Metadata {
    properties = properties == null ? Map.of() : Map.copyOf(properties);
  }

  public Optional<String> nameOpt() {
    return Optional.ofNullable(name);
  }

  public Optional<String> imageOpt() {
    return Optional.ofNullable(image);
  }
}
