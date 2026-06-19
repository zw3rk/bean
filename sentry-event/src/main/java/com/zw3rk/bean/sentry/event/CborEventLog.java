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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * An append-only, length-prefixed log of {@link SentryEvent}s — the machine-readable feed
 * downstream central consumers (fork-tracker, aggregators) replay without a JSON parser. Each
 * record is {@code [u32 len][len bytes of SentryEventCodec]}. {@link #replay} stops at a torn tail
 * (a record left half-written by a crash), so a truncated log replays cleanly up to the last intact
 * event.
 *
 * <p>This is the structured complement to the human-readable {@code events.jsonl}: the ingest
 * writes both.
 */
public final class CborEventLog {

  private static final int HEADER_BYTES = 4;

  private CborEventLog() {}

  /** Append one event's CBOR to an open append-mode channel (caller forces/closes). */
  public static void append(FileChannel channel, byte[] eventCbor) {
    try {
      ByteBuffer buf = ByteBuffer.allocate(HEADER_BYTES + eventCbor.length);
      buf.putInt(eventCbor.length).put(eventCbor).flip();
      while (buf.hasRemaining()) {
        channel.write(buf);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("appending to cbor event log", e);
    }
  }

  /** Replay every intact event in {@code file} (oldest first); returns the count replayed. */
  public static long replay(Path file, Consumer<SentryEvent> consumer) {
    if (!Files.exists(file)) {
      return 0;
    }
    byte[] data;
    try {
      data = Files.readAllBytes(file);
    } catch (IOException e) {
      throw new UncheckedIOException("reading cbor event log " + file, e);
    }
    long count = 0;
    int off = 0;
    while (off + HEADER_BYTES <= data.length) {
      int len =
          ((data[off] & 0xFF) << 24)
              | ((data[off + 1] & 0xFF) << 16)
              | ((data[off + 2] & 0xFF) << 8)
              | (data[off + 3] & 0xFF);
      if (len < 0 || off + HEADER_BYTES + (long) len > data.length) {
        break; // torn tail — stop cleanly
      }
      byte[] record = new byte[len];
      System.arraycopy(data, off + HEADER_BYTES, record, 0, len);
      try {
        consumer.accept(SentryEventCodec.decode(record));
      } catch (RuntimeException corrupt) {
        break; // a corrupt record ends the replay (never crash the consumer)
      }
      off += HEADER_BYTES + len;
      count++;
    }
    return count;
  }
}
