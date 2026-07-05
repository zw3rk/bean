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
package com.zw3rk.bean.sentry.event;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class CborEventLogTest {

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

  @Test
  void appendsAndReplaysInOrderAndToleratesTornTail(@TempDir Path dir) throws IOException {
    Path log = dir.resolve("events.cbor.log");
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      for (long i = 0; i < 3; i++) {
        CborEventLog.append(ch, SentryEventCodec.encode(event(i)));
      }
      ch.force(true);
    }

    List<SentryEvent> replayed = new ArrayList<>();
    assertEquals(3, CborEventLog.replay(log, replayed::add));
    assertEquals("ev-0", replayed.get(0).eventId());
    assertEquals("ev-2", replayed.get(2).eventId());
    assertEquals(2, replayed.get(2).eventSeq());

    // A crash mid-append leaves a torn record — replay stops at the last intact one.
    Files.write(log, new byte[] {0x00, 0x00, 0x10, 0x00, 0x01, 0x02}, StandardOpenOption.APPEND);
    assertEquals(3, CborEventLog.replay(log, e -> {}), "torn tail ignored");
  }

  // Regression for the sentry-forktracker OOM (2026-07-04): a >2 GiB events.cbor.log made the old
  // Files.readAllBytes throw "OutOfMemoryError: Required array size too large" (a Java array can't
  // exceed Integer.MAX_VALUE bytes), crash-looping the fork tracker ~38k times. replay() now
  // STREAMS.

  @Test
  void streamsManyRecordsAcrossBufferBoundaries(@TempDir Path dir) throws IOException {
    // Far more records than fit in one read buffer — proves replay refills the stream rather than
    // loading the whole file. (The >2 GiB property is by construction: there is no readAllBytes.)
    Path log = dir.resolve("events.cbor.log");
    int n = 5000;
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      for (long i = 0; i < n; i++) {
        CborEventLog.append(ch, SentryEventCodec.encode(event(i)));
      }
      ch.force(true);
    }
    List<Long> seqs = new ArrayList<>();
    assertEquals(n, CborEventLog.replay(log, e -> seqs.add(e.eventSeq())));
    assertEquals(0L, seqs.get(0));
    assertEquals(n - 1L, seqs.get(n - 1));
  }

  @Test
  void tornRecordBodyStopsCleanly(@TempDir Path dir) throws IOException {
    Path log = dir.resolve("events.cbor.log");
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(event(0)));
      CborEventLog.append(ch, SentryEventCodec.encode(event(1)));
      ch.force(true);
    }
    // A header claiming 4096 bytes with only a few body bytes present (a body torn mid-write).
    Files.write(
        log, new byte[] {0x00, 0x00, 0x10, 0x00, 0x01, 0x02, 0x03}, StandardOpenOption.APPEND);
    assertEquals(2, CborEventLog.replay(log, e -> {}), "a torn record body ends the replay");
  }

  // ── incremental replay (replayFrom): the fork-tracker resumes at a byte offset instead of
  // re-reading the whole (growing) log every pass (#52). ─────────────────────────────────────────

  @Test
  void replayFromResumesAtByteOffsetAcrossAppends(@TempDir Path dir) throws IOException {
    Path log = dir.resolve("events.cbor.log");
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      for (long i = 0; i < 3; i++) {
        CborEventLog.append(ch, SentryEventCodec.encode(event(i)));
      }
      ch.force(true);
    }

    // First pass from 0 sees all 3 and returns the end offset (= the file size).
    List<Long> firstPass = new ArrayList<>();
    long off = CborEventLog.replayFrom(log, 0, e -> firstPass.add(e.eventSeq()));
    assertEquals(List.of(0L, 1L, 2L), firstPass);
    assertEquals(Files.size(log), off, "returned offset is the end of the log");

    // Append two more records; resuming at the saved offset sees ONLY the new two (no re-read).
    try (FileChannel ch =
        FileChannel.open(log, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(event(3)));
      CborEventLog.append(ch, SentryEventCodec.encode(event(4)));
      ch.force(true);
    }
    List<Long> secondPass = new ArrayList<>();
    long off2 = CborEventLog.replayFrom(log, off, e -> secondPass.add(e.eventSeq()));
    assertEquals(List.of(3L, 4L), secondPass, "only the newly-appended records are replayed");
    assertEquals(Files.size(log), off2);

    // A pass with nothing new advances nothing and replays nothing.
    List<Long> thirdPass = new ArrayList<>();
    assertEquals(off2, CborEventLog.replayFrom(log, off2, e -> thirdPass.add(e.eventSeq())));
    assertTrue(thirdPass.isEmpty());
  }

  @Test
  void replayFromLeavesOffsetAtTheStartOfATornTail(@TempDir Path dir) throws IOException {
    Path log = dir.resolve("events.cbor.log");
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(event(0)));
      CborEventLog.append(ch, SentryEventCodec.encode(event(1)));
      ch.force(true);
    }
    long intactEnd = Files.size(log);
    // A header claiming 4096 bytes with only a few present — a record torn mid-write.
    Files.write(log, new byte[] {0x00, 0x00, 0x10, 0x00, 0x01, 0x02}, StandardOpenOption.APPEND);

    List<Long> seen = new ArrayList<>();
    long off = CborEventLog.replayFrom(log, 0, e -> seen.add(e.eventSeq()));
    assertEquals(List.of(0L, 1L), seen, "the two intact records replay");
    assertEquals(
        intactEnd,
        off,
        "the offset stays at the torn record's start so it is picked up once whole");
  }

  @Test
  void replayFromReturnsOffsetUnchangedWhenLogShrankBelowIt(@TempDir Path dir) throws IOException {
    Path log = dir.resolve("events.cbor.log");
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(event(0)));
      ch.force(true);
    }
    long past = Files.size(log) + 1000; // an offset beyond EOF (as after a truncation/rotation)
    List<Long> seen = new ArrayList<>();
    assertEquals(past, CborEventLog.replayFrom(log, past, e -> seen.add(e.eventSeq())));
    assertTrue(seen.isEmpty(), "nothing replayed; caller detects size < offset and resets");
  }

  @Test
  void garbageHugeLengthPrefixIsRejectedWithoutHugeAllocation(@TempDir Path dir)
      throws IOException {
    // The direct regression: a corrupt length prefix must NOT drive a multi-GB array allocation. A
    // header of 0x7FFFFFFF (~2 GiB) is above the record guard, so replay stops cleanly.
    Path log = dir.resolve("events.cbor.log");
    try (FileChannel ch =
        FileChannel.open(
            log, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
      CborEventLog.append(ch, SentryEventCodec.encode(event(7)));
      ch.force(true);
    }
    Files.write(
        log, new byte[] {0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}, StandardOpenOption.APPEND);
    List<Long> seqs = new ArrayList<>();
    assertEquals(
        1,
        CborEventLog.replay(log, e -> seqs.add(e.eventSeq())),
        "garbage length prefix stops replay");
    assertEquals(7L, seqs.get(0));
  }
}
