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
package com.zw3rk.bean.sentry.ingest;

import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventJson;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * The MVP {@link MetadataSink}: appends each event as one JSON object per line to {@code
 * events.jsonl} (operator-readable; loadable into ClickHouse/DuckDB/jq). {@link #flush} forces the
 * channel so an acknowledged batch is durable. Thread-safe — many ingest request threads append
 * concurrently under one lock.
 */
public final class JsonlMetadataSink implements MetadataSink {

  private final FileChannel channel;
  private final Object lock = new Object();

  public JsonlMetadataSink(Path file) {
    try {
      if (file.getParent() != null) {
        Files.createDirectories(file.getParent());
      }
      // Torn-tail recovery (sentry #57): if a prior process died mid-write (crash / OOM-kill / ENOSPC —
      // Box A hit disk-full via forktracker #52/#53), the file can end with a partial, UN-terminated
      // line. Appending in O_APPEND would fuse the next event onto it, producing one malformed JSONL
      // line the ClickHouse loader chokes on. Detect it BEFORE the first append and terminate the torn
      // line with a newline. (An APPEND channel can't also be opened for READ, so peek the tail first.)
      boolean tornTail = tailIsUnterminated(file);
      this.channel =
          FileChannel.open(
              file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
      if (tornTail) {
        ByteBuffer nl = ByteBuffer.wrap(new byte[] {(byte) '\n'});
        while (nl.hasRemaining()) {
          channel.write(nl);
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("opening metadata sink " + file, e);
    }
  }

  /** True iff {@code file} exists, is non-empty, and its last byte is not {@code '\n'} (a torn line). */
  private static boolean tailIsUnterminated(Path file) throws IOException {
    if (!Files.exists(file)) {
      return false;
    }
    try (FileChannel r = FileChannel.open(file, StandardOpenOption.READ)) {
      long size = r.size();
      if (size == 0) {
        return false;
      }
      ByteBuffer last = ByteBuffer.allocate(1);
      r.read(last, size - 1);
      return last.get(0) != (byte) '\n';
    }
  }

  @Override
  public void accept(SentryEvent event) {
    byte[] line = (SentryEventJson.toJson(event) + "\n").getBytes(StandardCharsets.UTF_8);
    synchronized (lock) {
      try {
        ByteBuffer buf = ByteBuffer.wrap(line);
        while (buf.hasRemaining()) {
          channel.write(buf);
        }
      } catch (IOException e) {
        throw new UncheckedIOException("appending event metadata", e);
      }
    }
  }

  @Override
  public void flush() {
    synchronized (lock) {
      try {
        channel.force(false);
      } catch (IOException e) {
        throw new UncheckedIOException("flushing metadata sink", e);
      }
    }
  }

  @Override
  public void close() {
    synchronized (lock) {
      try {
        channel.force(false);
        channel.close();
      } catch (IOException e) {
        throw new UncheckedIOException("closing metadata sink", e);
      }
    }
  }
}
