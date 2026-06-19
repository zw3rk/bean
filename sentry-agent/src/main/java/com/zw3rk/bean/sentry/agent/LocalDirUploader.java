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
package com.zw3rk.bean.sentry.agent;

import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import com.zw3rk.bean.sentry.event.SentryEventJson;
import com.zw3rk.bean.sentry.protocol.SpoolingEventSink;
import com.zw3rk.bean.sentry.spool.Spool;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.ReentrantLock;

/**
 * The default uploader for a standalone edge agent: it decodes spooled events to one JSON object
 * per line in {@code <outDir>/events.jsonl} (so an operator can {@code tail -f} the live capture
 * stream) and writes each captured raw tx/block by content hash under {@code <outDir>/raw/}. No
 * server needed — useful for a demo, a single-box deployment, or a sentry whose host the central
 * pulls from. The wire-format uploads to a regional ingest gateway are a separate implementation.
 */
public final class LocalDirUploader implements EventUploader {

  private final Path eventsFile;
  private final Path rawDir;

  public LocalDirUploader(Path outDir) {
    try {
      Files.createDirectories(outDir);
      this.rawDir = outDir.resolve("raw");
      Files.createDirectories(rawDir);
      this.eventsFile = outDir.resolve("events.jsonl");
    } catch (IOException e) {
      throw new UncheckedIOException("preparing uploader output dir " + outDir, e);
    }
  }

  @Override
  public int drainOnce(SpoolingEventSink sink) {
    ReentrantLock lock = sink.lock();
    List<byte[]> events = new ArrayList<>();
    List<byte[]> raws = new ArrayList<>();
    long[] maxEventSeq = {-1};
    long[] maxRawSeq = {-1};

    // Snapshot the unacked records under the lock; ship + ack outside it.
    lock.lock();
    try {
      sink.eventSpool()
          .replayUnacked(
              (seq, r) -> {
                events.add(r);
                maxEventSeq[0] = Math.max(maxEventSeq[0], seq);
              });
      sink.rawSpool()
          .replayUnacked(
              (seq, r) -> {
                raws.add(r);
                maxRawSeq[0] = Math.max(maxRawSeq[0], seq);
              });
    } finally {
      lock.unlock();
    }
    if (events.isEmpty() && raws.isEmpty()) {
      return 0;
    }

    try {
      writeEvents(events);
      writeRaws(raws);
    } catch (RuntimeException shipFailed) {
      return 0; // leave everything unacked for the next cycle (never throw)
    }

    lock.lock();
    try {
      ackThrough(sink.eventSpool(), maxEventSeq[0]);
      ackThrough(sink.rawSpool(), maxRawSeq[0]);
    } finally {
      lock.unlock();
    }
    return events.size() + raws.size();
  }

  private void writeEvents(List<byte[]> events) {
    if (events.isEmpty()) {
      return;
    }
    StringBuilder sb = new StringBuilder(events.size() * 256);
    for (byte[] bytes : events) {
      sb.append(SentryEventJson.toJson(SentryEventCodec.decode(bytes))).append('\n');
    }
    append(eventsFile, sb.toString().getBytes(StandardCharsets.UTF_8));
  }

  private void writeRaws(List<byte[]> raws) {
    for (byte[] bytes : raws) {
      RawObject obj = RawObject.fromCbor(bytes);
      Path out = rawDir.resolve(obj.key());
      try {
        if (Files.exists(out)) {
          continue; // content-addressed: a body seen from many peers is stored once
        }
        Files.createDirectories(out.getParent());
        Files.write(
            out, obj.bytes(), StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
      } catch (IOException e) {
        throw new UncheckedIOException("writing raw object " + obj.key(), e);
      }
    }
  }

  private static void append(Path file, byte[] data) {
    try {
      Files.write(file, data, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("appending to " + file, e);
    }
  }

  private static void ackThrough(Spool spool, long seq) {
    if (seq >= 0) {
      spool.ackThrough(seq);
    }
  }
}
