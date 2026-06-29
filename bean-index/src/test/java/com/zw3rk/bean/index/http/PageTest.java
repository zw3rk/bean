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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/** The cursor-paging contract (increment A): limit clamping, cursor parsing, last-page envelope. */
final class PageTest {

  @Test
  void defaultsAndClamping() {
    assertEquals(Page.DEFAULT_LIMIT, Page.parse(null, null).limit());
    assertNull(Page.parse(null, null).after());
    assertEquals(1, Page.parse("0", null).limit(), "limit clamps up to 1");
    assertEquals(1, Page.parse("-5", null).limit(), "negative clamps to 1");
    assertEquals(Page.MAX_LIMIT, Page.parse(String.valueOf(Page.MAX_LIMIT + 99), null).limit());
    assertEquals(50, Page.parse("50", null).limit());
  }

  @Test
  void cursorRoundTrips() {
    Page p = Page.parse("10", "aabbcc");
    assertEquals(10, p.limit());
    assertEquals("aabbcc", java.util.HexFormat.of().formatHex(p.after()));
    assertNull(Page.parse("10", "").after(), "empty after is no cursor");
  }

  @Test
  void malformedInputsThrow() {
    assertThrows(NumberFormatException.class, () -> Page.parse("notanint", null));
    assertThrows(IllegalArgumentException.class, () -> Page.parse(null, "zznothex"));
  }

  @Test
  void envelopeLastPageHasNullCursor() {
    String full = Page.envelope(List.of("\"a\"", "\"b\""), new byte[] {0x01});
    assertTrue(full.contains("\"next_cursor\":\"01\""), full);
    String last = Page.envelope(List.of("\"a\""), null);
    assertTrue(last.contains("\"next_cursor\":null"), last);
    assertTrue(last.contains("\"items\":[\"a\"]"), last);
  }
}
