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
package com.zw3rk.bean.sentry.ingest.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.ingest.JsonlMetadataSink;
import com.zw3rk.bean.sentry.ingest.MetadataSink;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for sentry #57: a single malformed line in a 16.7M-line {@code events.jsonl} choked the
 * ClickHouse loader. Root cause: a prior process died mid-write (crash / OOM-kill / ENOSPC during the
 * forktracker #52/#53 disk-full incident), leaving a partial line with NO trailing newline; on reopen
 * {@link JsonlMetadataSink} appended (O_APPEND) with no torn-tail recovery, so the next event fused onto
 * the partial line — one un-parseable JSONL line.
 *
 * <p>Fix: on open, if the file is non-empty and its last byte is not {@code '\n'}, terminate the torn
 * line with a single newline BEFORE the first append. Idempotent, O(1) (one-byte tail read).
 */
final class Regression_57_jsonl_torn_tail {

  private static SentryEvent event(long seq) {
    byte[] id = new byte[32];
    id[31] = (byte) seq;
    return new SentryEvent(
        SentryEvent.SCHEMA_VERSION,
        "ev-" + seq,
        "s",
        "b",
        seq,
        1,
        1,
        0,
        "c",
        "h",
        "k",
        "preview",
        2L,
        "light-body",
        "v",
        new SentryPayload.TxIdSeen(id, 10, "n2n", true));
  }

  /** The bug: an un-terminated tail fuses with the next event. This FAILS before the fix (2 lines). */
  @Test
  void reopenOnTornTailTerminatesItSoTheNextEventIsItsOwnLine(@TempDir Path dir) throws IOException {
    Path jsonl = dir.resolve("events.jsonl");
    // A crash left a COMPLETE line followed by a PARTIAL, un-terminated line (no trailing '\n').
    Files.write(jsonl, "{\"complete\":1}\n{\"torn\":".getBytes(StandardCharsets.UTF_8));

    try (MetadataSink sink = new JsonlMetadataSink(jsonl)) {
      sink.accept(event(1));
      sink.flush();
    }

    List<String> lines = Files.readAllLines(jsonl);
    assertEquals(
        3, lines.size(), "torn tail terminated + event on its own line (a fused write would be 2)");
    // The torn fragment and the new event must never share a line.
    assertTrue(
        lines.stream().noneMatch(l -> l.contains("\"torn\"") && l.contains("ev-1")),
        "the new event must not be fused onto the torn partial line");
    // The last line is the clean, parseable new event.
    assertTrue(
        lines.get(2).startsWith("{") && lines.get(2).contains("ev-1"),
        "the appended event is a clean JSON line");
  }

  /** Idempotency: a properly-terminated tail must NOT gain a spurious blank line on reopen. */
  @Test
  void reopenOnTerminatedTailAddsNoBlankLine(@TempDir Path dir) throws IOException {
    Path jsonl = dir.resolve("events.jsonl");
    Files.write(jsonl, "{\"complete\":1}\n".getBytes(StandardCharsets.UTF_8));

    try (MetadataSink sink = new JsonlMetadataSink(jsonl)) {
      sink.accept(event(1));
      sink.flush();
    }

    List<String> lines = Files.readAllLines(jsonl);
    assertEquals(2, lines.size(), "no spurious blank line when the tail was already terminated");
    assertTrue(lines.get(1).contains("ev-1"), "event appended directly after the terminated line");
  }

  /** A fresh (empty) file must not get a leading blank line — the recovery only fires on a torn tail. */
  @Test
  void freshFileHasNoLeadingNewline(@TempDir Path dir) throws IOException {
    Path jsonl = dir.resolve("events.jsonl");

    try (MetadataSink sink = new JsonlMetadataSink(jsonl)) {
      sink.accept(event(0));
      sink.flush();
    }

    List<String> lines = Files.readAllLines(jsonl);
    assertEquals(1, lines.size(), "the first event is line 1 (no leading blank)");
    assertTrue(lines.get(0).contains("ev-0"));
  }
}
