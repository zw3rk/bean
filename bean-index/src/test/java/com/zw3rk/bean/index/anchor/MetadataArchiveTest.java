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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.anchor.MetadataArchive.AnchorRecord;
import com.zw3rk.bean.index.anchor.MetadataArchive.ArchiveRow;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link MetadataArchive}: routes a fetch verdict to (blob stored + OK row) / (no blob + MISMATCH)
 * / (no blob + UNFETCHABLE), using a fake {@link AnchorFetcher} and an in-memory {@link BlobStore}
 * so the routing is tested without HTTP.
 */
final class MetadataArchiveTest {

  private final Map<String, byte[]> stored = new HashMap<>();
  private final BlobStore store = stored::put;

  private static AnchorFetcher fixed(AnchorResolver.Verdict verdict, byte[] bytes) {
    return (url, hash) -> new AnchorResolver.Result(verdict, bytes);
  }

  private static AnchorFetcher fixed(AnchorResolver.Result result) {
    return (url, hash) -> result;
  }

  private static AnchorRecord pool(byte[] hash) {
    return new AnchorRecord("preview", "pool", "pool1abc", "https://pool.example/meta.json", hash);
  }

  @Test
  void okStoresBlobContentAddressedAndRowOk() {
    byte[] doc = "{\"ticker\":\"BEAN\"}".getBytes(StandardCharsets.UTF_8);
    byte[] hash = Blake2b.hash256(doc);
    MetadataArchive archive = new MetadataArchive(fixed(AnchorResolver.Verdict.OK, doc), store);

    ArchiveRow row = archive.archive(pool(hash), 1000L);

    String key = "raw/preview/meta/" + HexFormat.of().formatHex(hash);
    assertEquals("OK", row.hashVerified());
    assertEquals(key, row.r2ObjectKey(), "stored content-addressed by the anchor hash");
    assertArrayEquals(doc, stored.get(key), "the verified blob is persisted");
    assertEquals(Long.valueOf(1000L), row.fetchedAt());
    assertTrue(row.toJson().contains("\"hash_verified\":\"OK\""));
    assertTrue(row.toJson().contains("\"anchor_kind\":\"pool\""));
  }

  @Test
  void mismatchStoresNothing() {
    MetadataArchive archive =
        new MetadataArchive(fixed(AnchorResolver.Verdict.MISMATCH, null), store);

    ArchiveRow row =
        archive.archive(pool(Blake2b.hash256("x".getBytes(StandardCharsets.UTF_8))), 1000L);

    assertEquals("MISMATCH", row.hashVerified(), "published bytes != registered hash is recorded");
    assertEquals("", row.r2ObjectKey());
    assertTrue(stored.isEmpty(), "a mismatched blob is never stored as authoritative");
  }

  @Test
  void unfetchableRecordsRowWithNoBlobAndNullFetchedAt() {
    MetadataArchive archive =
        new MetadataArchive(fixed(AnchorResolver.Verdict.UNFETCHABLE, null), store);

    ArchiveRow row = archive.archive(pool(new byte[32]), 1000L);

    assertEquals("UNFETCHABLE", row.hashVerified());
    assertTrue(stored.isEmpty());
    assertNull(row.fetchedAt(), "never fetched ⇒ fetched_at is null");
    assertTrue(row.toJson().contains("\"fetched_at\":null"));
  }

  @Test
  void blockedMapsToUnfetchableInTheRow() {
    MetadataArchive archive =
        new MetadataArchive(fixed(AnchorResolver.Verdict.BLOCKED, null), store);
    ArchiveRow row = archive.archive(pool(new byte[32]), 1L);
    assertEquals(
        "UNFETCHABLE", row.hashVerified(), "BLOCKED collapses to the schema's UNFETCHABLE");
  }

  // ── ADR-0036: the FailReason (+ http_status/final_url) is persisted on the row ──────────────────

  @Test
  void okRowCarriesReasonStatusAndFinalUrl() {
    byte[] doc = "{\"ticker\":\"BEAN\"}".getBytes(StandardCharsets.UTF_8);
    byte[] hash = Blake2b.hash256(doc);
    AnchorResolver.Result ok =
        new AnchorResolver.Result(
            AnchorResolver.Verdict.OK, doc, AnchorResolver.FailReason.NONE, 200, "https://final/x");
    MetadataArchive archive = new MetadataArchive(fixed(ok), store);

    ArchiveRow row = archive.archive(pool(hash), 1000L);

    assertEquals("NONE", row.reason());
    assertEquals(200, row.httpStatus());
    assertEquals("https://final/x", row.finalUrl());
    assertTrue(row.toJson().contains("\"reason\":\"NONE\""));
    assertTrue(row.toJson().contains("\"http_status\":200"));
    assertTrue(row.toJson().contains("\"final_url\":\"https://final/x\""));
  }

  @Test
  void httpErrorRowCarriesReasonAndTerminalStatus() {
    AnchorResolver.Result err =
        new AnchorResolver.Result(
            AnchorResolver.Verdict.UNFETCHABLE,
            null,
            AnchorResolver.FailReason.HTTP_ERROR,
            404,
            "https://gone/meta");
    MetadataArchive archive = new MetadataArchive(fixed(err), store);

    ArchiveRow row = archive.archive(pool(new byte[32]), 1000L);

    assertEquals("UNFETCHABLE", row.hashVerified(), "bucket stays UNFETCHABLE");
    assertEquals("HTTP_ERROR", row.reason(), "the finer sub-cause is recorded");
    assertEquals(404, row.httpStatus());
    assertEquals("https://gone/meta", row.finalUrl());
  }

  @Test
  void blockedRowKeepsUnfetchableBucketButRecordsSsrfReason() {
    AnchorResolver.Result blocked =
        new AnchorResolver.Result(
            AnchorResolver.Verdict.BLOCKED,
            null,
            AnchorResolver.FailReason.SSRF_BLOCKED,
            0,
            "http://169.254.169.254/");
    MetadataArchive archive = new MetadataArchive(fixed(blocked), store);

    ArchiveRow row = archive.archive(pool(new byte[32]), 1000L);

    assertEquals("UNFETCHABLE", row.hashVerified());
    assertEquals(
        "SSRF_BLOCKED", row.reason(), "the BLOCKED sub-cause is now recoverable beneath UNFETCHABLE");
  }

  // ── ADR-0036 caveat: a retry must preserve the prior first_seen_onchain, not stamp it as now ────

  @Test
  void defaultArchiveStampsFirstSeenAsNow() {
    MetadataArchive archive =
        new MetadataArchive(fixed(AnchorResolver.Verdict.UNFETCHABLE, null), store);
    ArchiveRow row = archive.archive(pool(new byte[32]), 5000L);
    assertEquals(5000L, row.firstSeenOnchain(), "the per-block path stamps first-seen = now");
    assertEquals(5000L, row.updatedAt());
  }

  @Test
  void retryOverloadPreservesPriorFirstSeenOnchain() {
    byte[] doc = "{\"ticker\":\"BEAN\"}".getBytes(StandardCharsets.UTF_8);
    byte[] hash = Blake2b.hash256(doc);
    AnchorResolver.Result ok =
        new AnchorResolver.Result(
            AnchorResolver.Verdict.OK, doc, AnchorResolver.FailReason.NONE, 200, "https://x/meta");
    MetadataArchive archive = new MetadataArchive(fixed(ok), store);

    // A retry at now=9000 of an anchor first seen at 100 must NOT regress first_seen to 9000.
    ArchiveRow row = archive.archive(pool(hash), 9000L, 100L);

    assertEquals(100L, row.firstSeenOnchain(), "the true first-sight is carried forward on a retry");
    assertEquals(9000L, row.updatedAt(), "updated_at advances so the fresh OK supersedes on merge");
    assertEquals(Long.valueOf(9000L), row.fetchedAt(), "fetched_at is the retry fetch time");
  }
}
