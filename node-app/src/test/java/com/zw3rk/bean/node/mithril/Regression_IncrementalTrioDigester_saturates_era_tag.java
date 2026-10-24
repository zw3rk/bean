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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * NOD30-3 (2a): {@code IncrementalTrioDigester} must saturate out-of-int 64-bit era tags at {@link
 * Integer#MAX_VALUE} instead of narrowing — a bare {@code (int)} cast aliases {@code 2^32 + k} to
 * {@code k} and wraps tags {@code >= 2^31} negative.
 */
final class Regression_IncrementalTrioDigester_saturates_era_tag {

  private static int leadingArm(byte[] body) throws Exception {
    Method m = IncrementalTrioDigester.class.getDeclaredMethod("leadingArm", byte[].class);
    m.setAccessible(true);
    return (int) m.invoke(null, (Object) body);
  }

  /** {@code [tag]} with a 64-bit tag value. */
  private static byte[] body(long tag) {
    return new byte[] {
      (byte) 0x82,
      (byte) 0x1B,
      (byte) (tag >>> 56),
      (byte) (tag >>> 48),
      (byte) (tag >>> 40),
      (byte) (tag >>> 32),
      (byte) (tag >>> 24),
      (byte) (tag >>> 16),
      (byte) (tag >>> 8),
      (byte) tag
    };
  }

  @Test
  void aliasedAndWrappedTagsSaturate() throws Exception {
    // 2^32 + 6 narrows to 6 pre-fix (a Conway alias for a tag the node must not parse).
    assertEquals(Integer.MAX_VALUE, leadingArm(body((1L << 32) + 6)));
    // 2^31 wraps to Integer.MIN_VALUE pre-fix.
    assertEquals(Integer.MAX_VALUE, leadingArm(body(1L << 31)));
    // 2^64 - 1 (negative as signed) saturates too.
    assertEquals(Integer.MAX_VALUE, leadingArm(body(-1L)));
  }

  @Test
  void inRangeTagsAreUnchanged() throws Exception {
    assertEquals(0, leadingArm(new byte[] {(byte) 0x82, 0x00}));
    assertEquals(6, leadingArm(new byte[] {(byte) 0x82, 0x06}));
    assertEquals(
        Integer.MAX_VALUE,
        leadingArm(body(Integer.MAX_VALUE)),
        "exactly Integer.MAX_VALUE is in range and passes through");
  }
}
