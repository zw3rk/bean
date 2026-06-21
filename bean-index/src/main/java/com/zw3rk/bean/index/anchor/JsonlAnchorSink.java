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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A {@link MetadataAnchorSink} that appends each archive row as one JSON object per line to a
 * {@code metadata_anchor.jsonl} file — operator-readable and loadable into ClickHouse via {@code
 * load.sh} (the backfill path alongside the live {@link ClickHouseAnchorSink}). {@link #flush}
 * forces the channel so an accepted batch is durable. Thread-safe under one lock (mirrors the
 * ingest's {@code JsonlMetadataSink}).
 */
public final class JsonlAnchorSink implements MetadataAnchorSink, AutoCloseable {

  private final FileChannel channel;
  private final Object lock = new Object();

  public JsonlAnchorSink(Path file) {
    try {
      if (file.getParent() != null) {
        Files.createDirectories(file.getParent());
      }
      this.channel =
          FileChannel.open(
              file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("opening anchor sink " + file, e);
    }
  }

  @Override
  public void accept(MetadataArchive.ArchiveRow row) {
    byte[] line = (row.toJson() + "\n").getBytes(StandardCharsets.UTF_8);
    synchronized (lock) {
      try {
        ByteBuffer buf = ByteBuffer.wrap(line);
        while (buf.hasRemaining()) {
          channel.write(buf);
        }
      } catch (IOException e) {
        throw new UncheckedIOException("appending metadata anchor", e);
      }
    }
  }

  @Override
  public void flush() {
    synchronized (lock) {
      try {
        channel.force(false);
      } catch (IOException e) {
        throw new UncheckedIOException("flushing anchor sink", e);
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
        throw new UncheckedIOException("closing anchor sink", e);
      }
    }
  }
}
