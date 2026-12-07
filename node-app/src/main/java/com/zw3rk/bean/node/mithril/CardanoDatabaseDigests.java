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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * The Mithril cardano-database <b>digests list</b> — one {@code SHA-256(file)} digest per immutable
 * file — and the {@link MithrilMmr} root it produces. This is the cheap (≈KB-per-file, no file
 * bodies) artifact a bounded-fetch client uses to verify the certificate's {@code
 * cardano_database_merkle_root} (upstream {@code mithril-client}'s {@code
 * download_and_verify_digests}): rebuild the whole tree from the digest strings, and the root must
 * reproduce the certificate's signed protocol message.
 *
 * <p>Faithful to upstream ({@code CardanoDatabaseDigestListMessage}, {@code
 * cardano_immutable_digester::compute_merkle_tree}):
 *
 * <ul>
 *   <li>JSON shape: a flat array of {@code {"immutable_file_name": "NNNNN.chunk", "digest":
 *       "<64-hex>"}}.
 *   <li>One leaf per file; the <b>leaf bytes are the ASCII of the 64-char lowercase-hex digest
 *       string</b> (not the decoded 32 bytes — the string is only hashed when combined in the MMR).
 *   <li>Order: by immutable-file <b>number</b>, then by file name ({@code .chunk < .primary <
 *       .secondary} alphabetically) — i.e. upstream's {@code ImmutableFile} ordering. Parsing the
 *       number (rather than sorting the zero-padded string) stays correct past 99999 immutables.
 * </ul>
 */
public final class CardanoDatabaseDigests {

  private CardanoDatabaseDigests() {}

  /** One immutable file's entry: its name and its SHA-256 hex digest. */
  record Entry(long number, String fileName, String digestHex) {}

  /** Parse the digests JSON and compute the MMR root, returned as lowercase hex. */
  public static String rootHex(byte[] digestsJson) {
    return parseDigests(digestsJson).rootHex();
  }

  /** Parse the digests JSON once; the result derives the beacon binding and the MMR root. */
  public static ParsedDigests parseDigests(byte[] digestsJson) {
    return new ParsedDigests(parse(digestsJson));
  }

  /**
   * R5-S3-20: the single-parse form of the digests list — one JSON parse feeds both the SEC-F-1
   * beacon binding ({@link #maxImmutableNumber}) and the MMR root ({@link #rootHex}), so bind paths
   * never parse the same bytes twice.
   */
  public static final class ParsedDigests {
    private final List<Entry> entries;

    private ParsedDigests(List<Entry> entries) {
      this.entries = entries;
    }

    /**
     * SEC-F-1: the highest immutable-file number in the digests list — the beacon binding. Only
     * {@code NNNNN.chunk} / {@code NNNNN.primary} / {@code NNNNN.secondary} entries count (the
     * certified immutable files); empty when the list carries none. Substring/stream-free: the
     * digit prefix (5 or more) is checked char-by-char and the parsed {@code e.number()} is reused.
     */
    public OptionalLong maxImmutableNumber() {
      OptionalLong max = OptionalLong.empty();
      for (Entry e : entries) {
        String name = e.fileName();
        int dot = name.indexOf('.');
        // AD53: at least 5 digits before the first '.', all of them digits (>= 100000 counts).
        if (dot < 5
            || (!name.endsWith(".chunk")
                && !name.endsWith(".primary")
                && !name.endsWith(".secondary"))) {
          continue;
        }
        boolean digits = true;
        for (int i = 0; i < dot; i++) {
          char ch = name.charAt(i);
          if (ch < '0' || ch > '9') {
            digits = false;
            break;
          }
        }
        if (!digits) {
          continue;
        }
        long n = e.number();
        if (max.isEmpty() || n > max.getAsLong()) {
          max = OptionalLong.of(n);
        }
      }
      return max;
    }

    /** The MMR root over the digest leaves in upstream's canonical order, as lowercase hex. */
    public String rootHex() {
      List<Entry> sorted = new ArrayList<>(entries);
      sorted.sort(Comparator.comparingLong(Entry::number).thenComparing(Entry::fileName));
      List<byte[]> leaves = new ArrayList<>(sorted.size());
      for (Entry e : sorted) {
        leaves.add(e.digestHex().getBytes(StandardCharsets.US_ASCII));
      }
      return HexFormat.of().formatHex(MithrilMmr.computeRoot(leaves));
    }
  }

  /**
   * The <b>produce-side</b> root: compute the MMR root over an already-computed {@code
   * immutable_file_name -> lowercase-hex SHA-256(file)} map — the same tree/leaf/ordering the
   * verify side ({@link #rootHex}) uses, so the two can never diverge. Ordering is upstream's
   * {@code ImmutableFile} order (by file number, then {@code .chunk < .primary < .secondary}); the
   * leaf is the ASCII of the 64-char hex digest string (not the raw 32 bytes). Used by {@link
   * MithrilImmutableDigester} after it reconstructs and hashes each chunk trio from bean's store.
   */
  public static String rootHexFromDigests(Map<String, String> fileNameToDigestHex) {
    List<Entry> entries = new ArrayList<>(fileNameToDigestHex.size());
    for (Map.Entry<String, String> e : fileNameToDigestHex.entrySet()) {
      entries.add(new Entry(immutableNumber(e.getKey()), e.getKey(), e.getValue()));
    }
    entries.sort(Comparator.comparingLong(Entry::number).thenComparing(Entry::fileName));
    List<byte[]> leaves = new ArrayList<>(entries.size());
    for (Entry e : entries) {
      leaves.add(e.digestHex().getBytes(StandardCharsets.US_ASCII));
    }
    return HexFormat.of().formatHex(MithrilMmr.computeRoot(leaves));
  }

  /** The leaf node bytes (ASCII of each digest hex string), in upstream's canonical order. */
  static List<byte[]> orderedLeaves(byte[] digestsJson) {
    List<Entry> entries = parse(digestsJson);
    entries.sort(Comparator.comparingLong(Entry::number).thenComparing(Entry::fileName));
    List<byte[]> leaves = new ArrayList<>(entries.size());
    for (Entry e : entries) {
      leaves.add(e.digestHex().getBytes(StandardCharsets.US_ASCII));
    }
    return leaves;
  }

  /**
   * SEC-F-1: the highest immutable-file number in the digests list — the beacon binding. Only
   * {@code NNNNN.chunk} / {@code NNNNN.primary} / {@code NNNNN.secondary} entries count (the
   * certified immutable files); empty when the list carries none.
   */
  public static OptionalLong maxImmutableNumber(byte[] digestsJson) {
    return parseDigests(digestsJson).maxImmutableNumber();
  }

  /** Parse the digests array into entries, extracting the immutable number from each file name. */
  static List<Entry> parse(byte[] digestsJson) {
    Object root = DiagnosticsJson.parse(new String(digestsJson, StandardCharsets.UTF_8));
    if (!(root instanceof List<?> list)) {
      throw new IllegalArgumentException("digests JSON must be a top-level array");
    }
    List<Entry> entries = new ArrayList<>(list.size());
    for (Object o : list) {
      if (!(o instanceof Map<?, ?> obj)) {
        throw new IllegalArgumentException("digests entry must be an object");
      }
      Object name = obj.get("immutable_file_name");
      Object digest = obj.get("digest");
      if (!(name instanceof String fileName) || !(digest instanceof String digestHex)) {
        throw new IllegalArgumentException("digests entry missing immutable_file_name/digest");
      }
      entries.add(new Entry(immutableNumber(fileName), fileName, digestHex));
    }
    return entries;
  }

  /**
   * The immutable-file number prefix of {@code NNNNN.<type>} (e.g. {@code 26582} of "26582.chunk").
   */
  private static long immutableNumber(String fileName) {
    int dot = fileName.indexOf('.');
    if (dot <= 0) {
      throw new IllegalArgumentException("not an immutable file name: " + fileName);
    }
    try {
      return Long.parseLong(fileName, 0, dot, 10);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("not an immutable file name: " + fileName, e);
    }
  }
}
