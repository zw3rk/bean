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

import com.zw3rk.bean.index.http.JsonParser;
import com.zw3rk.bean.kalxas.model.AssetId;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * An in-memory off-chain Cardano Token Registry (CIP-26) overlay (ADR-0011, Tier&nbsp;1.5 CNT):
 * holds {@link Cip26Entry}s keyed by subject and resolves them for an {@link AssetId}. {@link
 * #parseEntry} reads the registry's signed-property JSON (each attestable property is {@code
 * {value, sequenceNumber, signatures}} — we take {@code value}; {@code subject} is unsigned). The
 * <b>live fetch</b> of the {@code cardano-foundation/cardano-token-registry} mapping files is a
 * documented network seam; this model + parser + overlay is the on-chain-independent logic.
 */
public final class Cip26Registry {

  private static final HexFormat HEX = HexFormat.of();

  private final Map<String, Cip26Entry> bySubject = new HashMap<>();

  /** The CIP-26 subject for an asset: base16 {@code policyId ‖ assetName}. */
  public static String subjectOf(AssetId asset) {
    return HEX.formatHex(asset.policyId()) + HEX.formatHex(asset.assetName());
  }

  public Cip26Registry register(Cip26Entry entry) {
    bySubject.put(entry.subject(), Objects.requireNonNull(entry, "entry"));
    return this;
  }

  /** Parse + register a registry mapping file's JSON. */
  public Cip26Registry add(String mappingJson) {
    return register(parseEntry(mappingJson));
  }

  public Optional<Cip26Entry> lookup(AssetId asset) {
    return Optional.ofNullable(bySubject.get(subjectOf(asset)));
  }

  /** Registry decimals for an asset, if registered (else the caller defaults to 0 / CIP-68). */
  public OptionalInt decimals(AssetId asset) {
    return lookup(asset).map(Cip26Entry::decimalsOpt).orElse(OptionalInt.empty());
  }

  /** Parse a CIP-26 mapping file (signed-property form) into a {@link Cip26Entry}. */
  public static Cip26Entry parseEntry(String mappingJson) {
    Object parsed = JsonParser.parse(mappingJson);
    if (!(parsed instanceof Map<?, ?> map)) {
      throw new IllegalArgumentException("CIP-26 entry must be a JSON object");
    }
    String subject = stringValue(map.get("subject"));
    if (subject == null) {
      throw new IllegalArgumentException("CIP-26 entry missing 'subject'");
    }
    return new Cip26Entry(
        subject,
        propertyString(map, "name"),
        propertyString(map, "ticker"),
        propertyInt(map, "decimals"),
        propertyString(map, "url"),
        propertyString(map, "description"),
        propertyString(map, "logo"));
  }

  /** The {@code value} of a signed property (or a bare scalar, tolerantly), as a string. */
  private static String propertyString(Map<?, ?> map, String key) {
    return stringValue(propertyValue(map.get(key)));
  }

  private static Integer propertyInt(Map<?, ?> map, String key) {
    Object v = propertyValue(map.get(key));
    if (v == null) {
      return null;
    }
    if (!(v instanceof Long n) || n < 0 || n > Integer.MAX_VALUE) {
      throw new IllegalArgumentException(
          "CIP-26 property '" + key + "' must be a non-negative integer");
    }
    return n.intValue();
  }

  /** Unwrap a signed property {@code {value, sequenceNumber, signatures}} to its {@code value}. */
  private static Object propertyValue(Object property) {
    if (property instanceof Map<?, ?> signed) {
      return signed.get("value");
    }
    return property; // tolerate a bare value (some registries / tests omit the wrapper)
  }

  private static String stringValue(Object o) {
    return o instanceof String s ? s : null;
  }
}
