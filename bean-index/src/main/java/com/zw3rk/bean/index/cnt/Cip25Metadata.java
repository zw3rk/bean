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

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * CIP-25 NFT metadata extracted from a mint transaction's label-721 metadata (ADR-0011,
 * Tier&nbsp;1.5 CNT). The {@code name} and {@code image} are CIP-25 required fields; {@code
 * mediaType} and {@code description} are common optional ones (a chunked {@code image}/{@code
 * description} — split into &le;64-byte pieces on-chain — is joined). {@code properties} is the full
 * decoded property map (text key → metadatum value: {@code String} / {@code byte[]} / {@code
 * java.math.BigInteger} / {@code List} / {@code Map}) so callers can read media files, attributes,
 * etc. without re-decoding.
 *
 * <p>Nullable fields are absent properties; prefer the {@code *Opt} accessors.
 *
 * @see <a href="https://cips.cardano.org/cip/CIP-25">CIP-25</a>
 */
public record Cip25Metadata(
    String name, String image, String mediaType, String description, Map<String, Object> properties) {

  public Cip25Metadata {
    properties = properties == null ? Map.of() : Map.copyOf(properties);
  }

  public Optional<String> nameOpt() {
    return Optional.ofNullable(name);
  }

  public Optional<String> imageOpt() {
    return Optional.ofNullable(image);
  }

  public Optional<String> mediaTypeOpt() {
    return Optional.ofNullable(mediaType);
  }

  public Optional<String> descriptionOpt() {
    return Optional.ofNullable(description);
  }

  /**
   * The CIP-25 {@code files} array (each entry typically a {@code {name, mediaType, src}} map), or
   * empty if none — already parsed into {@link #properties}, surfaced here for convenience.
   */
  @SuppressWarnings("unchecked")
  public List<Object> files() {
    Object f = properties.get("files");
    return f instanceof List<?> list ? (List<Object>) list : List.of();
  }
}
