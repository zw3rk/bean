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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * U-1 (lode/research/fuzzing/uplc-attack-surface.md): the flat term decoder is recursive-descent; a
 * deeply-nested program (e.g. nested {@code Force}) must <b>never</b> crash phase-2 with an
 * uncatchable {@code StackOverflowError} before the evaluator's budget runs. The decode runs on a
 * large-stack worker bounded by an explicit depth cap, so deep nesting fails closed with a clean
 * exception, and moderately-deep (but realistic-script-scale) terms still decode.
 */
final class FlatDecoderDepthTest {

  /** Minimal MSB-first flat bit writer matching {@code FlatReader.readBit}. */
  private static final class W {
    final List<Byte> out = new ArrayList<>();
    int cur, n;

    void bit(int b) {
      cur = (cur << 1) | (b & 1);
      if (++n == 8) {
        out.add((byte) cur);
        cur = 0;
        n = 0;
      }
    }

    void bits(int v, int k) {
      for (int i = k - 1; i >= 0; i--) bit((v >> i) & 1);
    }

    void natural(long v) {
      do {
        long chunk = v & 0x7f;
        v >>>= 7;
        bit(v != 0 ? 1 : 0);
        bits((int) chunk, 7);
      } while (v != 0);
    }

    byte[] done() {
      if (n > 0) {
        cur <<= (8 - n);
        out.add((byte) cur);
      }
      byte[] a = new byte[out.size()];
      for (int i = 0; i < a.length; i++) a[i] = out.get(i);
      return a;
    }
  }

  /** A flat program: version 1.0.0, then {@code depth} nested FORCE (tag 5), then ERROR (tag 6). */
  private static byte[] nestedForce(int depth) {
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0);
    for (int i = 0; i < depth; i++) w.bits(5, 4);
    w.bits(6, 4);
    return w.done();
  }

  @Test
  @Timeout(30)
  void deeplyNestedTermFailsClosedNotStackOverflow() {
    // Far past MAX_TERM_DEPTH (100k): must be a clean, bounded IllegalArgumentException — never a
    // StackOverflowError (which would propagate out of assertThrows and fail/abort the test).
    assertThrows(
        IllegalArgumentException.class,
        () -> UplcFlatDecoder.decode(nestedForce(500_000)),
        "a 500k-deep flat term must fail closed, not StackOverflow");
  }

  @Test
  @Timeout(30)
  void moderatelyDeepTermDecodesOnTheWorkerStack() {
    // ~25 KB of nested Force — well past the ~7k native-stack StackOverflow threshold of a default
    // platform thread, but under the cap; the large-stack worker decodes it without crashing.
    assertDoesNotThrow(
        () -> UplcFlatDecoder.decode(nestedForce(50_000)),
        "a 50k-deep term (below the cap) decodes on the worker stack, no StackOverflow");
  }
}
