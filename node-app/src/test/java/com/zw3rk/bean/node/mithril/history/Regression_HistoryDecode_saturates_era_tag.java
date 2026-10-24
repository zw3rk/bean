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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import org.junit.jupiter.api.Test;

/**
 * NOD30-3 (2b): {@link HistoryBlockDecode} must saturate out-of-int 64-bit era tags at {@link
 * Integer#MAX_VALUE} instead of narrowing — a bare {@code (int)} cast aliases {@code 2^32 + k} to
 * {@code k} and wraps tags {@code >= 2^31} negative, routing a foreign era into a real era's
 * decoder.
 */
final class Regression_HistoryDecode_saturates_era_tag {

  private static final ImmutableChunkInfo INFO = new ImmutableChunkInfo(21600L, false);

  /**
   * {@code [tag, ...]} with a 64-bit tag value (the body past the tag never decodes: the era is
   * refused first).
   */
  private static byte[] rawItem(long tag) {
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
  void aliasedAndWrappedTagsSaturateToUnparsedEra() {
    // 2^32 + 6 narrows to 6 pre-fix and enters the Conway decoder; post-fix it is refused.
    HistoryBlockDecode.Outcome aliased = HistoryBlockDecode.decode(rawItem((1L << 32) + 6), INFO);
    assertEquals(Integer.MAX_VALUE, aliased.eraTag());
    assertFalse(aliased.identityKnown());

    // 2^31 wraps to Integer.MIN_VALUE pre-fix and enters the Byron decoder.
    HistoryBlockDecode.Outcome wrapped = HistoryBlockDecode.decode(rawItem(1L << 31), INFO);
    assertEquals(Integer.MAX_VALUE, wrapped.eraTag());
    assertFalse(wrapped.identityKnown());
  }

  @Test
  void inRangeTagIsUnchanged() {
    // Tag 1 stays tag 1: the Byron header decode of the truncated body fails cleanly with the
    // tag preserved (the saturation only touches out-of-int tags).
    HistoryBlockDecode.Outcome byron =
        HistoryBlockDecode.decode(new byte[] {(byte) 0x82, 0x01}, INFO);
    assertEquals(1, byron.eraTag());
    assertFalse(byron.identityKnown());
  }
}
