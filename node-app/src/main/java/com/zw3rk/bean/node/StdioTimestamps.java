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
package com.zw3rk.bean.node;

import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.function.Supplier;

/**
 * Prefixes every line the node writes to {@code stdout}/{@code stderr} with a UTC timestamp.
 *
 * <p><b>Why.</b> bean's operational log had <em>no timestamps at all</em>: most of the node —
 * {@link ForgeAdoptionTracker}, the forge path, the periodic status lines — prints straight to
 * {@code System.out}, and only the handful of {@code System.Logger} call sites got a time from
 * JUL's default formatter. That makes {@code node.log} impossible to correlate with anything
 * external. Diagnosing the 2026-08-27 orphan-rate investigation needed the live log piped through
 * an ad-hoc stamping filter just to line bean's forges up against the relays' fly logs.
 *
 * <p>The format is {@link DateTimeFormatter#ISO_INSTANT} with milliseconds — deliberately the same
 * shape fly emits ({@code 2026-08-27T01:23:45.678Z}) so node and relay logs join directly, and
 * lexical order equals chronological order.
 *
 * <p><b>Byte-oriented on purpose.</b> The prefix is injected around {@code '\n'} (0x0A) in the raw
 * byte stream. UTF-8 continuation bytes are all &ge; 0x80, so 0x0A can only ever be a real newline
 * — a char-oriented scan could split the multi-byte emoji this log is full of. Partial writes (a
 * {@code printf} that builds a line in pieces) share one prefix, because the prefix is emitted at
 * the first byte AFTER a newline, not per write.
 *
 * <p>Opt out with {@code -Dcardano.bean.log.timestamps=false} for byte-identical passthrough.
 */
public final class StdioTimestamps {

  /** Set to {@code false} to restore the historical un-prefixed output. */
  public static final String PROPERTY = "cardano.bean.log.timestamps";

  private static final DateTimeFormatter FORMAT =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
          .withZone(java.time.ZoneOffset.UTC);

  /** Bytes written per line beyond the payload: the stamp plus its trailing space. */
  private static final int STAMP_BYTES = 25;

  private static boolean installed;

  private StdioTimestamps() {}

  /**
   * Wrap {@code System.out} and {@code System.err}. Idempotent — a second call is a no-op, so an
   * entry point that delegates to another cannot double-prefix.
   */
  public static synchronized void install() {
    if (installed) {
      return;
    }
    installed = true;
    if (!enabled()) {
      return;
    }
    System.setOut(printStream(System.out));
    System.setErr(printStream(System.err));
  }

  private static PrintStream printStream(OutputStream raw) {
    return new PrintStream(wrap(raw, Instant::now), true, StandardCharsets.UTF_8);
  }

  static boolean enabled() {
    return !"false".equalsIgnoreCase(System.getProperty(PROPERTY, "true"));
  }

  /** Testable seam: wrap {@code out}, taking the current time from {@code clock}. */
  static OutputStream wrap(OutputStream out, Supplier<Instant> clock) {
    return wrap(out, clock, enabled());
  }

  static OutputStream wrap(OutputStream out, Supplier<Instant> clock, boolean enabled) {
    return enabled ? new LinePrefixingStream(out, clock) : out;
  }

  /**
   * Emits {@code <timestamp> } before the first byte of each line. Synchronised on itself: without
   * it two threads mid-line would interleave and a prefix could land inside another thread's line.
   */
  private static final class LinePrefixingStream extends FilterOutputStream {

    private final Supplier<Instant> clock;
    private boolean atLineStart = true;

    /**
     * The stamp is identical for every line inside the same millisecond, and under load that is
     * thousands of lines. Formatting it once per millisecond instead of once per line removes a
     * {@link DateTimeFormatter} run and a {@code String}→UTF-8 encode from the hot path, which
     * matters because this stream is a global lock: at a few thousand log lines a second every
     * writing thread in the node serialises through it.
     */
    private long stampMillis = Long.MIN_VALUE;

    private byte[] stampBytes = new byte[0];

    /** Scratch for joining the stamp and the line into ONE downstream write. */
    private byte[] joined = new byte[512];

    LinePrefixingStream(OutputStream out, Supplier<Instant> clock) {
      super(out);
      this.clock = clock;
    }

    private byte[] stamp() {
      Instant now = clock.get();
      long millis = now.toEpochMilli();
      if (millis != stampMillis) {
        stampMillis = millis;
        stampBytes = (FORMAT.format(now) + ' ').getBytes(StandardCharsets.UTF_8);
      }
      return stampBytes;
    }

    @Override
    public synchronized void write(int b) throws IOException {
      if (atLineStart) {
        writePrefix();
      }
      out.write(b);
      atLineStart = (b == '\n');
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) throws IOException {
      int start = off;
      int end = off + len;
      for (int i = off; i < end; i++) {
        if (b[i] != '\n') {
          continue;
        }
        if (atLineStart) {
          // One downstream write for stamp+line, not two: a line-buffered console doubles the
          // syscall count otherwise, and at flood volumes that is the dominant cost here.
          writeJoined(stamp(), b, start, i - start + 1);
        } else {
          out.write(b, start, i - start + 1); // through the newline inclusive
        }
        atLineStart = true;
        start = i + 1;
      }
      if (start < end) { // a trailing partial line
        if (atLineStart) {
          writePrefix();
        }
        out.write(b, start, end - start);
        atLineStart = false;
      }
    }

      private void writePrefix() throws IOException {
      out.write(stamp());
      atLineStart = false;
    }

    private void writeJoined(byte[] prefix, byte[] b, int off, int len) throws IOException {
      int total = prefix.length + len;
      if (joined.length < total) {
        joined = new byte[Math.max(total, joined.length * 2)];
      }
      System.arraycopy(prefix, 0, joined, 0, prefix.length);
      System.arraycopy(b, off, joined, prefix.length, len);
      out.write(joined, 0, total);
    }

    @Override
    public synchronized void flush() throws IOException {
      out.flush();
    }
  }
}
