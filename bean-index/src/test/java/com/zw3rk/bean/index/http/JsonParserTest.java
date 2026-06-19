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
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The minimal JSON parser used by the Ogmios bridge (ADR-0011; rules 4/8). */
final class JsonParserTest {

  @Test
  void parsesObjectArrayAndScalars() {
    Map<?, ?> m = (Map<?, ?>) JsonParser.parse("{\"a\":1,\"b\":[true,null,\"x\"],\"c\":2.5,\"d\":\"\"}");
    assertEquals(1L, m.get("a"));
    List<?> b = (List<?>) m.get("b");
    assertEquals(Boolean.TRUE, b.get(0));
    assertNull(b.get(1));
    assertEquals("x", b.get(2));
    assertEquals(2.5, m.get("c"));
    assertEquals("", m.get("d"));
  }

  @Test
  void parsesEscapes() {
    assertEquals("a\nb\tA", JsonParser.parse("\"a\\nb\\t\\u0041\""));
  }

  @Test
  void emptyContainers() {
    assertTrue(((Map<?, ?>) JsonParser.parse("{}")).isEmpty());
    assertTrue(((List<?>) JsonParser.parse("[]")).isEmpty());
  }

  @Test
  void rejectsMalformed() {
    assertThrows(IllegalArgumentException.class, () -> JsonParser.parse("{bad}"));
    assertThrows(IllegalArgumentException.class, () -> JsonParser.parse("1 2"));
    assertThrows(IllegalArgumentException.class, () -> JsonParser.parse("[1,]"));
  }
}
