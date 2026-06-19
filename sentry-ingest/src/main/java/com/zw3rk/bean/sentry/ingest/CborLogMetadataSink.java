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

import com.zw3rk.bean.sentry.event.CborEventLog;
import com.zw3rk.bean.sentry.event.SentryEvent;
import com.zw3rk.bean.sentry.event.SentryEventCodec;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A {@link MetadataSink} that appends each event to the machine-readable {@link CborEventLog} — the
 * structured feed downstream consumers (fork-tracker, aggregators) replay without a JSON parser.
 * Thread-safe; {@link #flush} forces the channel so an acknowledged batch is durable.
 */
public final class CborLogMetadataSink implements MetadataSink {

  private final FileChannel channel;
  private final Object lock = new Object();

  public CborLogMetadataSink(Path file) {
    try {
      if (file.getParent() != null) {
        Files.createDirectories(file.getParent());
      }
      this.channel =
          FileChannel.open(
              file, StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    } catch (IOException e) {
      throw new UncheckedIOException("opening cbor event log " + file, e);
    }
  }

  @Override
  public void accept(SentryEvent event) {
    byte[] encoded = SentryEventCodec.encode(event);
    synchronized (lock) {
      CborEventLog.append(channel, encoded);
    }
  }

  @Override
  public void flush() {
    synchronized (lock) {
      try {
        channel.force(false);
      } catch (IOException e) {
        throw new UncheckedIOException("flushing cbor event log", e);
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
        throw new UncheckedIOException("closing cbor event log", e);
      }
    }
  }
}
