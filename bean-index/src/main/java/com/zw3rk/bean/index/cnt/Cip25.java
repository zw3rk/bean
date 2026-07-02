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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * CIP-25 NFT-metadata extraction from a mint transaction's auxiliary data (ADR-0011, Tier&nbsp;1.5
 * CNT). It reaches the {@code {label => metadatum}} map through every auxiliary-data shape (Alonzo+
 * {@code #6.259({0 => metadata, …})}, the bare Shelley map, the Allegra {@code [metadata, scripts]}
 * array — mirroring {@code ConwayTx.requireValidMetadata}), reads label <b>721</b>, and decodes the
 * {@code {policy => {asset_name => {name, image, …}}}} structure.
 *
 * <p>Handles CIP-25 <b>v1</b> (policy/asset keys as text — hex-decoded when they look like hex,
 * else UTF-8) and <b>v2</b> (policy/asset keys as raw byte strings), and joins chunked {@code
 * image}/{@code description} arrays. The convention is "the latest mint with a positive quantity
 * wins"; this class decodes one transaction's metadata — the ingest path applies the latest-wins
 * rule across history.
 *
 * @see <a href="https://cips.cardano.org/cip/CIP-25">CIP-25</a>
 */
public final class Cip25 {

  /** The CIP-25 transaction-metadata label. */
  public static final BigInteger LABEL_721 = BigInteger.valueOf(721);

  private static final int MAX_DEPTH = 64; // CBOR-DEPTH: metadata may nest but not unboundedly

  private Cip25() {}

  /**
   * Every asset's CIP-25 metadata in {@code auxData}'s label-721 entry; empty if none/malformed.
   */
  public static Map<AssetId, Cip25Metadata> extractAll(byte[] auxData) {
    if (auxData == null || auxData.length == 0) {
      return Map.of();
    }
    Map<Object, Object> labels;
    try {
      labels = locateLabelMap(auxData);
    } catch (RuntimeException malformed) {
      return Map.of(); // untrusted plumbing: a bad aux blob yields no metadata, never a crash
    }
    Object root = labels.get(LABEL_721);
    Map<Object, Object> cip25 = asMap(root);
    if (cip25 == null) {
      return Map.of();
    }

    Map<AssetId, Cip25Metadata> out = new LinkedHashMap<>();
    for (Map.Entry<Object, Object> policyEntry : cip25.entrySet()) {
      if (policyEntry.getKey() instanceof String s && s.equals("version")) {
        continue; // the sibling version field, not a policy
      }
      Map<Object, Object> assetMap = asMap(policyEntry.getValue());
      byte[] policy = toBytes(policyEntry.getKey());
      if (assetMap == null || policy == null) {
        continue;
      }
      for (Map.Entry<Object, Object> assetEntry : assetMap.entrySet()) {
        Map<Object, Object> props = asMap(assetEntry.getValue());
        byte[] assetName = toBytes(assetEntry.getKey());
        if (props == null || assetName == null) {
          continue;
        }
        out.put(new AssetId(policy, assetName), buildMetadata(props));
      }
    }
    return out;
  }

  /** The CIP-25 metadata for one asset, if present in {@code auxData}. */
  public static Optional<Cip25Metadata> find(byte[] auxData, byte[] policyId, byte[] assetName) {
    return Optional.ofNullable(extractAll(auxData).get(new AssetId(policyId, assetName)));
  }

  /**
   * The distinct top-level transaction-metadata labels in {@code auxData} (Koios {@code
   * tx_metalabels} / {@code tx_by_metalabel}) — the integer keys of the {@code {label =>
   * metadatum}} map, unwrapping the auxiliary-data envelope. Empty for absent/malformed aux data
   * (never throws).
   */
  public static java.util.List<Long> labels(byte[] auxData) {
    if (auxData == null || auxData.length == 0) {
      return java.util.List.of();
    }
    Map<Object, Object> map;
    try {
      map = locateLabelMap(auxData);
    } catch (RuntimeException malformed) {
      return java.util.List.of();
    }
    java.util.List<Long> out = new java.util.ArrayList<>();
    for (Object key : map.keySet()) {
      if (key instanceof BigInteger b) {
        try {
          out.add(b.longValueExact());
        } catch (ArithmeticException tooBig) {
          // a label beyond signed-long range is not a known CIP label; skip it
        }
      }
    }
    return out;
  }

  /**
   * The full {@code {label => transaction_metadatum}} map of a transaction's auxiliary data,
   * unwrapping the era envelope (Alonzo+ {@code #6.259}, bare Shelley map, or Allegra {@code
   * [metadata, scripts]}). Labels are {@link BigInteger}; values are a generic metadatum tree —
   * {@link BigInteger} / {@code byte[]} / {@link String} / {@link java.util.List} / {@link Map}.
   * Empty for absent/malformed aux data (never throws). This is the same decode CIP-25/CIP-68 use,
   * surfaced whole for the per-tx metadata index (task #65).
   */
  public static Map<Object, Object> labelMap(byte[] auxData) {
    if (auxData == null || auxData.length == 0) {
      return Map.of();
    }
    try {
      return locateLabelMap(auxData);
    } catch (RuntimeException malformed) {
      return Map.of();
    }
  }

  // ---- navigation ------------------------------------------------------------------------------

  /** Decode the {@code {label => metadatum}} map, unwrapping the auxiliary-data envelope. */
  private static Map<Object, Object> locateLabelMap(byte[] auxData) {
    CborReader r = new CborReader(MemorySegment.ofArray(auxData));
    switch (r.peekMajorType()) {
      case 6 -> { // Alonzo+: #6.259({ 0 => metadata, 1 => native, … })
        r.readTag();
        if (r.peekMajorType() != 5) {
          return Map.of();
        }
        long n = requireDefinite(r.readMapHeader());
        for (long i = 0; i < n; i++) {
          Object key = readMetadatum(r, 0);
          if (key instanceof BigInteger b && b.signum() == 0) {
            return asMapOrEmpty(readMetadatum(r, 0));
          }
          r.skipValue();
        }
        return Map.of();
      }
      case 5 -> { // Shelley: the bare {label => metadatum} map
        return asMapOrEmpty(readMetadatum(r, 0));
      }
      case 4 -> { // Allegra/Mary: [ metadata, [native_script] ]
        long n = r.readArrayHeader();
        return n > 0 ? asMapOrEmpty(readMetadatum(r, 0)) : Map.of();
      }
      default -> {
        return Map.of();
      }
    }
  }

  /** Read one {@code transaction_metadatum} into a generic value tree. */
  private static Object readMetadatum(CborReader r, int depth) {
    if (depth > MAX_DEPTH) {
      throw new IllegalStateException("metadata nesting exceeds " + MAX_DEPTH);
    }
    int mt = r.peekMajorType();
    return switch (mt) {
      case 0, 1 -> r.readBigInteger();
      case 2 -> r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      case 3 -> r.readTextString();
      case 4 -> {
        long n = requireDefinite(r.readArrayHeader());
        List<Object> list = new ArrayList<>((int) Math.min(n, 1024));
        for (long i = 0; i < n; i++) {
          list.add(readMetadatum(r, depth + 1));
        }
        yield list;
      }
      case 5 -> {
        long n = requireDefinite(r.readMapHeader());
        LinkedHashMap<Object, Object> map = new LinkedHashMap<>();
        for (long i = 0; i < n; i++) {
          Object key = readMetadatum(r, depth + 1);
          map.put(key, readMetadatum(r, depth + 1));
        }
        yield map;
      }
      case 6 -> {
        r.readTag();
        yield readMetadatum(r, depth + 1);
      }
      default -> throw new IllegalStateException("unsupported metadatum major type " + mt);
    };
  }

  // ---- field extraction ------------------------------------------------------------------------

  private static Cip25Metadata buildMetadata(Map<Object, Object> props) {
    Map<String, Object> typed = new LinkedHashMap<>();
    for (Map.Entry<Object, Object> e : props.entrySet()) {
      if (e.getKey() instanceof String k) {
        typed.put(k, e.getValue());
      }
    }
    return new Cip25Metadata(
        asString(typed.get("name")),
        joinString(typed.get("image")),
        asString(typed.get("mediaType")),
        joinString(typed.get("description")),
        typed);
  }

  private static String asString(Object o) {
    return o instanceof String s ? s : null;
  }

  /**
   * A text field that may be a single string or a chunked array of strings (CIP-25 >64-byte
   * fields).
   */
  private static String joinString(Object o) {
    if (o instanceof String s) {
      return s;
    }
    if (o instanceof List<?> chunks) {
      StringBuilder sb = new StringBuilder();
      for (Object c : chunks) {
        if (c instanceof String s) {
          sb.append(s);
        }
      }
      return sb.toString();
    }
    return null;
  }

  /**
   * A policy/asset key as raw bytes: byte string as-is; text hex-decoded when it looks hex, else
   * UTF-8.
   */
  private static byte[] toBytes(Object key) {
    if (key instanceof byte[] b) {
      return b;
    }
    if (key instanceof String s) {
      return isHex(s) ? HexFormat.of().parseHex(s) : s.getBytes(StandardCharsets.UTF_8);
    }
    return null;
  }

  private static boolean isHex(String s) {
    if (s.isEmpty() || (s.length() & 1) != 0) {
      return false;
    }
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
      if (!hex) {
        return false;
      }
    }
    return true;
  }

  @SuppressWarnings("unchecked")
  private static Map<Object, Object> asMap(Object o) {
    return o instanceof Map<?, ?> m ? (Map<Object, Object>) m : null;
  }

  private static Map<Object, Object> asMapOrEmpty(Object o) {
    Map<Object, Object> m = asMap(o);
    return m == null ? Map.of() : m;
  }

  private static long requireDefinite(long count) {
    if (count < 0) {
      throw new IllegalStateException("indefinite-length metadata container unsupported");
    }
    return count;
  }
}
