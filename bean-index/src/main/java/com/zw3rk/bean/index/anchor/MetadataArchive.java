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
package com.zw3rk.bean.index.anchor;

import java.util.HexFormat;
import java.util.Objects;

/**
 * The durable off-chain metadata archive (Workstream E; lode/plan/bean-sentry-enrichment-design.md
 * §E). Given an on-chain {@link AnchorRecord} it fetches + fail-closed verifies the document via an
 * {@link AnchorFetcher} and, on success, stores the verified bytes <b>content-addressed by their
 * hash</b> in a {@link BlobStore} ({@code raw/<network>/meta/<hash>}) — so the bytes survive the
 * source URL rotting. Every outcome produces an {@link ArchiveRow} for {@code
 * sentry.metadata_anchor}: a {@code MISMATCH} (published bytes ≠ the registered hash) and an {@code
 * UNFETCHABLE} are recorded, never silently dropped. A {@link AnchorResolver.Verdict#BLOCKED}
 * (SSRF/scheme) maps to {@code UNFETCHABLE} in the row (the schema's verdict set is
 * OK/MISMATCH/UNFETCHABLE).
 */
public final class MetadataArchive {

  /** An on-chain anchor to archive: {@code (url, Blake2b-256 hash)} plus its subject. */
  public record AnchorRecord(
      String network, String kind, String subjectId, String url, byte[] hash) {
    public AnchorRecord {
      Objects.requireNonNull(network, "network");
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(subjectId, "subjectId");
      Objects.requireNonNull(url, "url");
      hash = Objects.requireNonNull(hash, "hash").clone();
    }

    /** The on-chain hash. The returned array is a copy. */
    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /**
   * One {@code sentry.metadata_anchor} row. {@link #toJson()} renders it as a JSONEachRow object
   * whose keys match the schema columns; {@code fetched_at} is {@code null} when never fetched.
   */
  public record ArchiveRow(
      String network,
      String anchorKind,
      String subjectId,
      String anchorUrl,
      String anchorHash,
      String r2ObjectKey,
      String hashVerified,
      String ticker,
      String name,
      String homepage,
      long firstSeenOnchain,
      Long fetchedAt,
      long updatedAt) {

    public String toJson() {
      StringBuilder b = new StringBuilder(256).append('{');
      field(b, "network", network).append(',');
      field(b, "anchor_kind", anchorKind).append(',');
      field(b, "subject_id", subjectId).append(',');
      field(b, "anchor_url", anchorUrl).append(',');
      field(b, "anchor_hash", anchorHash).append(',');
      field(b, "r2_object_key", r2ObjectKey).append(',');
      field(b, "hash_verified", hashVerified).append(',');
      field(b, "ticker", ticker).append(',');
      field(b, "name", name).append(',');
      field(b, "homepage", homepage).append(',');
      b.append("\"first_seen_onchain\":").append(firstSeenOnchain).append(',');
      b.append("\"fetched_at\":")
          .append(fetchedAt == null ? "null" : fetchedAt.toString())
          .append(',');
      b.append("\"updated_at\":").append(updatedAt);
      return b.append('}').toString();
    }

    private static StringBuilder field(StringBuilder b, String key, String value) {
      return b.append('"').append(key).append("\":").append(quote(value));
    }

    private static String quote(String s) {
      StringBuilder b = new StringBuilder(s.length() + 2).append('"');
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        switch (c) {
          case '"' -> b.append("\\\"");
          case '\\' -> b.append("\\\\");
          case '\n' -> b.append("\\n");
          case '\r' -> b.append("\\r");
          case '\t' -> b.append("\\t");
          default -> {
            if (c < 0x20) {
              b.append(String.format("\\u%04x", (int) c));
            } else {
              b.append(c);
            }
          }
        }
      }
      return b.append('"').toString();
    }
  }

  private final AnchorFetcher fetcher;
  private final BlobStore store;
  private final AnchorMetadataParser parser;

  /** No label parsing — the row's ticker/name/homepage stay empty. */
  public MetadataArchive(AnchorFetcher fetcher, BlobStore store) {
    this(fetcher, store, AnchorMetadataParser.none());
  }

  /** {@code parser} fills the row's ticker/name/homepage from an OK-verified blob (item 3). */
  public MetadataArchive(AnchorFetcher fetcher, BlobStore store, AnchorMetadataParser parser) {
    this.fetcher = Objects.requireNonNull(fetcher, "fetcher");
    this.store = Objects.requireNonNull(store, "store");
    this.parser = Objects.requireNonNull(parser, "parser");
  }

  /** Fetch + verify {@code rec}; on OK store the blob; return the row to load into ClickHouse. */
  public ArchiveRow archive(AnchorRecord rec, long nowEpochSec) {
    String hashHex = HexFormat.of().formatHex(rec.hash());
    String key = "raw/" + rec.network() + "/meta/" + hashHex;
    AnchorResolver.Result res = fetcher.resolve(rec.url(), rec.hash());
    return switch (res.verdict()) {
      case OK -> {
        store.put(key, res.bytes());
        AnchorMetadataParser.Parsed labels = parser.parse(rec.kind(), res.bytes());
        yield row(rec, hashHex, key, "OK", nowEpochSec, nowEpochSec, labels);
      }
      case MISMATCH ->
          row(
              rec,
              hashHex,
              "",
              "MISMATCH",
              nowEpochSec,
              nowEpochSec,
              AnchorMetadataParser.Parsed.EMPTY);
      case UNFETCHABLE, BLOCKED ->
          row(
              rec,
              hashHex,
              "",
              "UNFETCHABLE",
              null,
              nowEpochSec,
              AnchorMetadataParser.Parsed.EMPTY);
    };
  }

  private static ArchiveRow row(
      AnchorRecord rec,
      String hashHex,
      String objectKey,
      String verdict,
      Long fetchedAt,
      long now,
      AnchorMetadataParser.Parsed labels) {
    return new ArchiveRow(
        rec.network(),
        rec.kind(),
        rec.subjectId(),
        rec.url(),
        hashHex,
        objectKey,
        verdict,
        orEmpty(labels.ticker()),
        orEmpty(labels.name()),
        orEmpty(labels.homepage()),
        now,
        fetchedAt,
        now);
  }

  private static String orEmpty(String s) {
    return s == null ? "" : s;
  }
}
