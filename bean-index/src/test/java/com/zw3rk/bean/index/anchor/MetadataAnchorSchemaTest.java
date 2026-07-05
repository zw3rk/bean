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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * ADR-0036 §Decision 3 additive schema: {@code sentry.metadata_anchor} must gain {@code reason},
 * {@code http_status} and {@code final_url} both as inline {@code CREATE TABLE} columns (a fresh box
 * is born with them) and as idempotent {@code ALTER TABLE … ADD COLUMN IF NOT EXISTS} migrations (an
 * already-created table gains them safe-while-live), mirroring the {@code dex_pool_state} precedent.
 * The {@code hash_verified} domain stays {@code OK|MISMATCH|UNFETCHABLE} — {@code reason} is finer.
 */
final class MetadataAnchorSchemaTest {

  private static String schema() throws IOException {
    for (Path p :
        List.of(
            Path.of("config/sentry-clickhouse/schema.sql"),
            Path.of("../config/sentry-clickhouse/schema.sql"))) {
      if (Files.exists(p)) {
        return Files.readString(p);
      }
    }
    throw new IllegalStateException("config/sentry-clickhouse/schema.sql not found from cwd");
  }

  @Test
  void metadataAnchorHasAdditiveReasonColumns() throws IOException {
    String sql = schema();

    // The inline CREATE TABLE carries the three new columns (fresh box).
    assertTrue(
        sql.contains("reason") && sql.contains("http_status") && sql.contains("final_url"),
        "the three new columns appear in the schema");

    // Idempotent migrations for an existing table (mirroring the dex_pool_state ALTER precedent).
    assertTrue(
        sql.contains(
            "ALTER TABLE sentry.metadata_anchor ADD COLUMN IF NOT EXISTS reason"),
        "reason ALTER migration present");
    assertTrue(
        sql.contains(
            "ALTER TABLE sentry.metadata_anchor ADD COLUMN IF NOT EXISTS http_status"),
        "http_status ALTER migration present");
    assertTrue(
        sql.contains(
            "ALTER TABLE sentry.metadata_anchor ADD COLUMN IF NOT EXISTS final_url"),
        "final_url ALTER migration present");

    // hash_verified stays a 3-value domain — reason is the finer axis, not a widening.
    assertTrue(
        sql.contains("OK | MISMATCH | UNFETCHABLE"),
        "hash_verified domain comment unchanged (not widened)");
  }
}
