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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * Regression (AR4-04): SO_TIMEOUT is a per-read window that resets on any byte, so a peer dribbling
 * one byte per window stretches a single SDU read forever — never completing the frame, holding a
 * slot at ~zero bandwidth. {@link StreamBearer#readFully} now bounds the TOTAL wall-clock time of
 * one read; a frame that will not complete in time is torn down (MuxException → the responder's
 * teardown), independent of per-read progress.
 */
final class Regression_ar404_bearer_per_sdu_deadline {

  /** An InputStream that hands back exactly one byte per read call — the dribble shape. */
  private static InputStream oneBytePerRead() {
    return new InputStream() {
      @Override
      public int read() {
        return 0;
      }

      @Override
      public int read(byte[] b, int off, int len) {
        b[off] = 0x2a;
        return 1; // always makes 1 byte of progress → SO_TIMEOUT would never fire
      }
    };
  }

  private static InputStream allAtOnce(byte[] data) {
    return new java.io.ByteArrayInputStream(data);
  }

  /** (−) A dribbling peer (1 byte/read) cannot stretch one SDU past the absolute deadline. */
  @Test
  void dribbleExceedsThePerSduDeadline() {
    StreamBearer bearer =
        new StreamBearer(oneBytePerRead(), new ByteArrayOutputStream(), 1L); // 1 ns deadline
    assertThrows(
        MuxException.class,
        () -> bearer.readFully(new byte[8], 0, 8),
        "a never-completing dribbled SDU must be torn down at the deadline");
  }

  /** (+) A conforming peer delivering the whole frame promptly is unaffected. */
  @Test
  void completeFrameWithinDeadlineSucceeds() {
    byte[] data = new byte[8];
    StreamBearer bearer =
        new StreamBearer(allAtOnce(data), new ByteArrayOutputStream(), 60_000_000_000L);
    assertDoesNotThrow(() -> bearer.readFully(new byte[8], 0, 8));
  }

  /** (+) Deadline disabled (≤ 0) preserves the prior unbounded behaviour for a complete frame. */
  @Test
  void disabledDeadlineCompletes() {
    byte[] data = new byte[8];
    StreamBearer bearer = new StreamBearer(allAtOnce(data), new ByteArrayOutputStream(), 0L);
    assertDoesNotThrow(() -> bearer.readFully(new byte[8], 0, 8));
  }
}
