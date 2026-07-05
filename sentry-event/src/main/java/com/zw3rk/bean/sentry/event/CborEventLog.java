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

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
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

  // Guard on a single record's length: no real SentryEvent approaches this (a tx/block body is ≤
  // ~100
  // KB), so it only bounds a garbage/torn length prefix — replay must never try to allocate a
  // multi-GB
  // record array off a corrupt header.
  private static final int MAX_RECORD_BYTES = 64 * 1024 * 1024; // 64 MiB

  private static final int READ_BUFFER_BYTES = 1 << 20; // 1 MiB stream buffer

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

  /**
   * Replay every intact event in {@code file} (oldest first); returns the count replayed.
   *
   * <p>STREAMS the log one length-prefixed record at a time — it must NOT read the whole file into
   * memory. The log is append-only and unbounded; once it exceeds ~2 GiB the old {@code
   * Files.readAllBytes} threw {@code OutOfMemoryError: Required array size too large} (a single
   * Java array can't exceed {@code Integer.MAX_VALUE} bytes), which crash-looped the fork tracker.
   * A torn/short tail (a record left half-written by a crash) ends the replay cleanly, so a
   * truncated log still replays up to the last intact event. Memory is bounded by the largest
   * single record, not the file size.
   */
  public static long replay(Path file, Consumer<SentryEvent> consumer) {
    if (!Files.exists(file)) {
      return 0;
    }
    long count = 0;
    byte[] header = new byte[HEADER_BYTES];
    try (InputStream in = new BufferedInputStream(Files.newInputStream(file), READ_BUFFER_BYTES)) {
      while (readFully(in, header, HEADER_BYTES)) {
        int len =
            ((header[0] & 0xFF) << 24)
                | ((header[1] & 0xFF) << 16)
                | ((header[2] & 0xFF) << 8)
                | (header[3] & 0xFF);
        if (len < 0 || len > MAX_RECORD_BYTES) {
          break; // torn / garbage length prefix — stop cleanly
        }
        byte[] record = new byte[len];
        if (!readFully(in, record, len)) {
          break; // torn tail — the record is not fully present
        }
        try {
          consumer.accept(SentryEventCodec.decode(record));
        } catch (RuntimeException corrupt) {
          break; // a corrupt record ends the replay (never crash the consumer)
        }
        count++;
      }
    } catch (IOException e) {
      throw new UncheckedIOException("reading cbor event log " + file, e);
    }
    return count;
  }

  /**
   * <b>Incrementally</b> replay only the records that begin at or after {@code startOffset} (a byte
   * position into the append-only log), and return the byte offset just past the <em>last fully
   * decoded</em> record — the resume point for the next call. Feeds every intact event to {@code
   * consumer}, in order.
   *
   * <p>This is the streaming complement to {@link #replay}: a long-running consumer (the
   * fork-tracker) keeps the returned offset and passes it back next pass, so it processes only the
   * bytes appended since — never re-reads the whole (multi-GB, growing) log every interval. A
   * torn/short tail is <b>not</b> consumed: the returned offset stays at the start of the
   * incomplete record, so once the writer finishes appending it the next call picks it up. Memory
   * is bounded by the largest single record, exactly like {@link #replay}.
   *
   * <p><b>Append-only assumption.</b> The offset is only valid while the log grows in place (the
   * current design; log rotation is a separate follow-up). If the file has shrunk below {@code
   * startOffset} (a truncation/rotation), {@code startOffset} is returned unchanged and nothing is
   * replayed — the caller is expected to detect {@code size < offset} and reset to 0.
   *
   * @param file the log; a missing file replays nothing and returns {@code startOffset}
   * @param startOffset the byte offset to resume from (0 = from the beginning)
   * @param consumer receives each intact event, oldest first
   * @return the byte offset past the last fully decoded record (≥ {@code startOffset})
   */
  public static long replayFrom(Path file, long startOffset, Consumer<SentryEvent> consumer) {
    if (!Files.exists(file) || startOffset < 0) {
      return Math.max(0, startOffset);
    }
    long consumed = startOffset;
    byte[] header = new byte[HEADER_BYTES];
    try (InputStream in = new BufferedInputStream(Files.newInputStream(file), READ_BUFFER_BYTES)) {
      if (startOffset > 0) {
        try {
          in.skipNBytes(startOffset);
        } catch (EOFException shrunk) {
          return startOffset; // the log shrank below the offset — caller resets to 0
        }
      }
      while (readFully(in, header, HEADER_BYTES)) {
        int len =
            ((header[0] & 0xFF) << 24)
                | ((header[1] & 0xFF) << 16)
                | ((header[2] & 0xFF) << 8)
                | (header[3] & 0xFF);
        if (len < 0 || len > MAX_RECORD_BYTES) {
          break; // torn / garbage length prefix — stop; do NOT advance past it
        }
        byte[] record = new byte[len];
        if (!readFully(in, record, len)) {
          break; // torn tail — the record is not fully present; leave the offset at its start
        }
        try {
          consumer.accept(SentryEventCodec.decode(record));
        } catch (RuntimeException corrupt) {
          break; // a corrupt record ends the replay (never crash the consumer)
        }
        consumed += (long) HEADER_BYTES + len; // only advance once a record is fully consumed
      }
    } catch (IOException e) {
      throw new UncheckedIOException("reading cbor event log " + file, e);
    }
    return consumed;
  }

  /**
   * Read exactly {@code n} bytes into {@code buf[0..n)}; {@code false} if EOF is hit first (torn).
   */
  private static boolean readFully(InputStream in, byte[] buf, int n) throws IOException {
    int off = 0;
    while (off < n) {
      int r = in.read(buf, off, n - off);
      if (r < 0) {
        return false;
      }
      off += r;
    }
    return true;
  }
}
