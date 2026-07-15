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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for C4 / NET-01 / INDEX-1: {@link WebSocketFraming#readFrame} reassembled a fragmented
 * (FIN=0) message by appending each continuation frame to a {@code ByteArrayOutputStream} with
 * <em>no aggregate cap</em>. Each individual frame is bounded to {@code MAX_PAYLOAD} (16&nbsp;MiB),
 * but the reassembled total was unbounded — an unauthenticated remote could stream continuation
 * frames indefinitely and OOM the shared indexer JVM (which also runs ingest).
 *
 * <p>The fix enforces {@code buf.size() + cont.length <= MAX_PAYLOAD} inside the continuation loop
 * and closes with RFC&nbsp;6455 status 1009 ("message too big"). This test streams two fragments
 * whose combined length is one byte over the cap and asserts a clean {@link
 * WebSocketFraming.ProtocolViolation} with close code 1009 — not unbounded growth.
 */
final class Regression_C4_websocket_continuation_aggregate_cap {

  private static final int MAX_PAYLOAD = 16 * 1024 * 1024;
  private static final int HALF = MAX_PAYLOAD / 2; // 8 MiB

  /** A lazily-generated stream of {@code count} zero bytes (no backing array). */
  private static InputStream zeros(long count) {
    return new InputStream() {
      private long remaining = count;

      @Override
      public int read() {
        if (remaining <= 0) {
          return -1;
        }
        remaining--;
        return 0;
      }

      @Override
      public int read(byte[] b, int off, int n) {
        if (remaining <= 0) {
          return -1;
        }
        int k = (int) Math.min(n, remaining);
        Arrays.fill(b, off, off + k, (byte) 0);
        remaining -= k;
        return k;
      }
    };
  }

  /**
   * A masked data-frame header with a 64-bit length. {@code firstByte} carries FIN + opcode (0x01 =
   * text FIN=0, 0x00 = continuation FIN=0). The mask is all-zero so the payload passes through
   * unchanged.
   */
  private static InputStream frameHeader(int firstByte, long len) {
    return new ByteArrayInputStream(
        new byte[] {
          (byte) firstByte,
          (byte) (0x80 | 127), // masked + 64-bit length follows
          (byte) (len >>> 56),
          (byte) (len >>> 48),
          (byte) (len >>> 40),
          (byte) (len >>> 32),
          (byte) (len >>> 24),
          (byte) (len >>> 16),
          (byte) (len >>> 8),
          (byte) len,
          0, 0, 0, 0 // 4-byte mask (all zero)
        });
  }

  @Test
  void continuationFramesExceedingMaxPayloadCloseWith1009() {
    // Fragment 1: text, FIN=0, 8 MiB. Fragment 2: continuation, FIN=0, 8 MiB + 1.
    // Aggregate = MAX_PAYLOAD + 1 → must be rejected before unbounded growth.
    InputStream stream =
        new SequenceInputStream(
            Collections.enumeration(
                List.of(
                    frameHeader(0x01, HALF),
                    zeros(HALF),
                    frameHeader(0x00, HALF + 1L),
                    zeros(HALF + 1L))));

    WebSocketFraming.ProtocolViolation ex =
        assertThrows(
            WebSocketFraming.ProtocolViolation.class, () -> WebSocketFraming.readFrame(stream));
    assertEquals(1009, ex.closeCode, "over-cap reassembly must close with 1009 (message too big)");
  }

  @Test
  void fragmentedMessageAtTheCapStillReassembles() throws Exception {
    // Two fragments summing to exactly MAX_PAYLOAD must succeed (boundary is inclusive).
    InputStream stream =
        new SequenceInputStream(
            Collections.enumeration(
                List.of(
                    frameHeader(0x01, HALF),
                    zeros(HALF),
                    frameHeader(0x80, HALF), // continuation with FIN=1
                    zeros(HALF))));

    WebSocketFraming.Frame frame = WebSocketFraming.readFrame(stream);
    assertEquals(WebSocketFraming.OP_TEXT, frame.opcode());
    assertEquals(MAX_PAYLOAD, frame.payload().length);
  }
}
