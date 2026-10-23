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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * The Mithril {@code ancillary_manifest.json} that signs the ledger-state ("ancillary") files of a
 * Cardano-database snapshot — the files bean actually loads (the stake-based multi-signature covers
 * the immutable block files, which bean does not load; the ancillary files carry this separate
 * Ed25519 signature instead). Mirrors upstream {@code AncillaryFilesManifest} / {@code
 * SignableManifest}:
 *
 * <ul>
 *   <li>{@code data} — a map {@code path -> lowercase-hex SHA-256(file)}, iterated in Rust {@code
 *       BTreeMap<PathBuf>} (component-wise) order;
 *   <li>{@code signature} — Ed25519 over {@link #computeHash()}.
 * </ul>
 *
 * <p>{@link #computeHash()} is the exact message the IOG ancillary key signs: SHA-256 over each
 * entry's {@code path.bytes ‖ sha256hex.bytes} in canonical order. Verified byte-for-byte against
 * the upstream {@code compute_hash} vectors in {@code AncillaryManifestTest}.
 *
 * @param sortedEntries the manifest entries in canonical (PathBuf-component) order
 * @param signature the raw 64-byte Ed25519 signature, or {@code null} for an unsigned manifest
 *     (used only to build the to-be-signed message in tests). <b>The accessor returns a defensive
 *     copy.</b>
 */
public record AncillaryManifest(List<Entry> sortedEntries, byte[] signature) {

  /** One signed file: its path (relative to the ancillary base dir) and its lowercase SHA-256. */
  public record Entry(String path, String sha256Hex) {}

  /**
   * Canonical ordering of paths = Rust {@code Path} Ord: component-wise, each component by bytes.
   */
  static final Comparator<String> PATH_ORDER = AncillaryManifest::comparePaths;

  /** Defensive copy + canonical sort in the compact constructor (entries arrive in any order). */
  public AncillaryManifest {
    sortedEntries =
        sortedEntries.stream().sorted(Comparator.comparing(Entry::path, PATH_ORDER)).toList();
    signature = signature == null ? null : signature.clone();
  }

  /** The raw 64-byte signature (defensive copy), or {@code null} if unsigned. */
  @Override
  public byte[] signature() {
    return signature == null ? null : signature.clone();
  }

  /** Build from {@code {path, sha256hex}} pairs (test/helper); {@code signature} may be null. */
  static AncillaryManifest of(String[][] pairs, byte[] signature) {
    List<Entry> entries = new ArrayList<>(pairs.length);
    for (String[] p : pairs) {
      entries.add(new Entry(p[0], p[1]));
    }
    return new AncillaryManifest(entries, signature);
  }

  /**
   * Parse {@code ancillary_manifest.json}: {@code {"data": {path: sha256hex, ...}, "signature":
   * <protocol-key hex>}}. The signature must be present (a Mithril ancillary manifest is always
   * signed) — throws {@link IllegalArgumentException} otherwise.
   */
  @SuppressWarnings("unchecked")
  public static AncillaryManifest parse(byte[] json) {
    Object root = DiagnosticsJson.parse(new String(json, StandardCharsets.UTF_8));
    if (!(root instanceof Map<?, ?> obj)) {
      throw new IllegalArgumentException("ancillary manifest is not a JSON object");
    }
    Object data = obj.get("data");
    if (!(data instanceof Map<?, ?> dataMap)) {
      throw new IllegalArgumentException("ancillary manifest has no 'data' object");
    }
    List<Entry> entries = new ArrayList<>();
    for (Map.Entry<String, Object> e : ((Map<String, Object>) dataMap).entrySet()) {
      if (!(e.getValue() instanceof String hex)) {
        throw new IllegalArgumentException(
            "ancillary manifest hash for " + e.getKey() + " not a string");
      }
      entries.add(new Entry(e.getKey(), hex));
    }
    Object sig = obj.get("signature");
    if (!(sig instanceof String sigHex)) {
      throw new IllegalArgumentException("ancillary manifest is missing its signature");
    }
    return new AncillaryManifest(entries, decodeProtocolKeyHex(sigHex, 64));
  }

  /**
   * The message the ancillary Ed25519 key signs (upstream {@code
   * AncillaryFilesManifest::compute_hash}): SHA-256 over each entry's {@code path.bytes ‖
   * sha256hex.bytes}, in canonical order.
   */
  public byte[] computeHash() {
    MessageDigest md = sha256();
    for (Entry e : sortedEntries) {
      md.update(e.path().getBytes(StandardCharsets.UTF_8));
      md.update(e.sha256Hex().getBytes(StandardCharsets.UTF_8));
    }
    return md.digest();
  }

  static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e); // never on a standard JVM
    }
  }

  // ----- canonical path ordering (Rust Path Ord) -----

  private static int comparePaths(String a, String b) {
    List<String> ca = components(a);
    List<String> cb = components(b);
    int n = Math.min(ca.size(), cb.size());
    for (int i = 0; i < n; i++) {
      int c = compareByBytes(ca.get(i), cb.get(i));
      if (c != 0) {
        return c;
      }
    }
    return Integer.compare(ca.size(), cb.size());
  }

  private static List<String> components(String path) {
    // Rust normalizes repeated/trailing separators away; split on '/' and drop empties.
    List<String> out = new ArrayList<>();
    for (String c : path.split("/")) {
      if (!c.isEmpty()) {
        out.add(c);
      }
    }
    return out;
  }

  private static int compareByBytes(String x, String y) {
    byte[] bx = x.getBytes(StandardCharsets.UTF_8);
    byte[] by = y.getBytes(StandardCharsets.UTF_8);
    int n = Math.min(bx.length, by.length);
    for (int i = 0; i < n; i++) {
      int c = Integer.compare(bx[i] & 0xff, by[i] & 0xff);
      if (c != 0) {
        return c;
      }
    }
    return Integer.compare(bx.length, by.length);
  }

  // ----- Mithril ProtocolKey hex codec -----

  /**
   * Decode a Mithril {@code ProtocolKey} hex string to {@code expectedLen} raw bytes. Mithril ships
   * two interchangeable codecs and its own {@code decode_key} tries one then the other, so bean
   * accepts both: plain bytes-hex (the hex decodes directly to {@code expectedLen} bytes — e.g. the
   * 64-byte signature) and "json-hex" (the hex decodes to the ASCII of a JSON byte array {@code
   * [b0,b1,…]} — e.g. the {@code ancillary.vkey} file GitHub ships).
   */
  public static byte[] decodeProtocolKeyHex(String hex, int expectedLen) {
    byte[] raw = HexFormat.of().parseHex(hex.trim());
    if (raw.length == expectedLen) {
      return raw; // plain bytes-hex
    }
    // json-hex: the decoded bytes are the ASCII of a JSON integer array.
    Object parsed = DiagnosticsJson.parse(new String(raw, StandardCharsets.US_ASCII));
    if (!(parsed instanceof List<?> arr) || arr.size() != expectedLen) {
      throw new IllegalArgumentException(
          "protocol key hex decodes to neither "
              + expectedLen
              + " bytes nor a "
              + expectedLen
              + "-element JSON array");
    }
    byte[] out = new byte[expectedLen];
    for (int i = 0; i < expectedLen; i++) {
      Object elem = arr.get(i);
      if (!(elem instanceof Long || elem instanceof Integer)) {
        throw new IllegalArgumentException("protocol key byte is not an integral number: " + elem);
      }
      long v = ((Number) elem).longValue();
      if (v < 0 || v > 255) {
        throw new IllegalArgumentException("protocol key byte out of range: " + v);
      }
      out[i] = (byte) v;
    }
    return out;
  }
}
