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
package com.zw3rk.bean.observability.tip;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

final class TipEventSinkContextV1Test {

  @Test
  void contextTakesImmutableSnapshots() {
    Map<String, String> options = new HashMap<>(Map.of("key", "value"));
    List<String> producerIds = new ArrayList<>(List.of("pool"));
    TipEventSinkContextV1 context = new TipEventSinkContextV1(options, producerIds, "abc123");
    options.clear();
    producerIds.clear();

    assertEquals(Map.of("key", "value"), context.options());
    assertEquals(List.of("pool"), context.producerIds());
    assertEquals("abc123", context.nodeVersion());
    assertThrows(UnsupportedOperationException.class, () -> context.options().put("x", "y"));
    assertThrows(UnsupportedOperationException.class, () -> context.producerIds().add("x"));
  }
}
