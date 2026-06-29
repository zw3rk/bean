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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertLinesMatch;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The producer-startup forge-restarts CSV ({@link ProducerService#recordRestart} and friends, #61).
 * The producer self-annotates each (re)start + build version into {@code forge-restarts-<net>.csv}
 * so {@code forge-metrics.R} can mark restart/version events on the forge PDF — replacing the
 * manual append in the deploy swap script. Locks: the exact {@code ts_iso,network,version} row
 * format, that a fresh file gets the header, that a restart APPENDS (never truncates) so history
 * accumulates across restarts, and that the write is gated on producer mode (a pure relay/follow
 * run writes nothing).
 */
final class ProducerServiceRestartsCsvTest {

  private static final String HEADER = "ts_iso,network,version";

  // (+) The pure row format: exactly ts_iso,network,version, newline-terminated for append.
  @Test
  void rowHasTheThreeColumnsAndTrailingNewline() {
    String row = ProducerService.forgeRestartsRow("2026-06-29T12:07:05Z", "preview", "1a8bfdb00");
    assertTrue(row.endsWith("\n"), "row must be newline-terminated for append");
    String[] c = row.trim().split(",", -1);
    assertEquals(3, c.length, row);
    assertEquals("2026-06-29T12:07:05Z", c[0]); // ts_iso (injected, deterministic)
    assertEquals("preview", c[1]); // network
    assertEquals("1a8bfdb00", c[2]); // version (git short hash)
  }

  // (+) A fresh (absent) file gets the header line, then the row.
  @Test
  void headerWrittenWhenFileAbsent(@TempDir Path dir) throws IOException {
    Path csv = dir.resolve("forge-restarts-preview.csv");
    assertFalse(Files.exists(csv), "precondition: file does not exist yet");

    ProducerService.appendForgeRestart(csv, "2026-06-29T12:07:05Z", "preview", "1a8bfdb00");

    List<String> lines = Files.readAllLines(csv);
    assertLinesMatch(List.of(HEADER, "2026-06-29T12:07:05Z,preview,1a8bfdb00"), lines);
  }

  // (+) A restart on an existing file APPENDS — the prior rows (and header) survive, so the restart
  // history accumulates across deploys instead of being overwritten.
  @Test
  void appendsWithoutTruncatingExistingRows(@TempDir Path dir) throws IOException {
    Path csv = dir.resolve("forge-restarts-preprod.csv");
    // First start.
    ProducerService.appendForgeRestart(csv, "2026-06-29T10:00:00Z", "preprod", "aaaaaaaaa");
    // A later restart on a NEW build.
    ProducerService.appendForgeRestart(csv, "2026-06-29T12:07:05Z", "preprod", "bbbbbbbbb");

    List<String> lines = Files.readAllLines(csv);
    assertLinesMatch(
        List.of(
            HEADER,
            "2026-06-29T10:00:00Z,preprod,aaaaaaaaa",
            "2026-06-29T12:07:05Z,preprod,bbbbbbbbb"),
        lines);
  }

  // (+) The gated producer entry: in producer mode it writes the header + one row and reports true.
  @Test
  void producerStartupWritesOneRow(@TempDir Path dir) throws IOException {
    Path csv = dir.resolve("forge-restarts-mainnet.csv");

    boolean wrote =
        ProducerService.recordRestart(
            /* producerMode= */ true, csv, "2026-06-29T12:07:05Z", "mainnet", "1a8bfdb00");

    assertTrue(wrote, "a producer start must record a restart row");
    assertLinesMatch(
        List.of(HEADER, "2026-06-29T12:07:05Z,mainnet,1a8bfdb00"), Files.readAllLines(csv));
  }

  // (-) A non-producer run (pure relay/follower) records NOTHING: no file, no row, returns false.
  @Test
  void nonProducerRunWritesNothing(@TempDir Path dir) {
    Path csv = dir.resolve("forge-restarts-preview.csv");

    boolean wrote =
        ProducerService.recordRestart(
            /* producerMode= */ false, csv, "2026-06-29T12:07:05Z", "preview", "1a8bfdb00");

    assertFalse(wrote, "a non-producer run must not record a restart");
    assertFalse(Files.exists(csv), "no forge-restarts file may be created off the producer path");
  }
}
