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
package com.zw3rk.bean.sentry.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Positive and adversarial bounds for the sentry-local pool-pair JSON adapter. */
final class PoolPairSnapshotJsonTest {

  @Test
  void parsesTheRequiredSnapshotScalarShapes() {
    Object decoded =
        PoolPairSnapshotJson.parse(
            "{\"pairs\":[{\"pool_id\":\"ab\",\"ada\":true}],\"tip\":{\"slot\":42}}");
    Map<?, ?> root = (Map<?, ?>) decoded;
    assertEquals(42L, ((Map<?, ?>) root.get("tip")).get("slot"));
    assertEquals("ab", ((Map<?, ?>) ((List<?>) root.get("pairs")).getFirst()).get("pool_id"));
  }

  @Test
  void rejectsOversizeDeepAndLongStringInputs() {
    assertThrows(
        IllegalArgumentException.class,
        () -> PoolPairSnapshotJson.parse(" ".repeat(PoolPairSnapshotJson.MAX_CHARS + 1)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PoolPairSnapshotJson.parse(
                "[".repeat(PoolPairSnapshotJson.MAX_DEPTH + 2)
                    + "0"
                    + "]".repeat(PoolPairSnapshotJson.MAX_DEPTH + 2)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PoolPairSnapshotJson.parse(
                "\"" + "a".repeat(PoolPairSnapshotJson.MAX_STRING_CHARS + 1) + "\""));
  }

  @Test
  void rejectsMalformedAndTrailingInput() {
    assertThrows(IllegalArgumentException.class, () -> PoolPairSnapshotJson.parse("{\"a\":}"));
    assertThrows(IllegalArgumentException.class, () -> PoolPairSnapshotJson.parse("{} garbage"));
    assertThrows(IllegalArgumentException.class, () -> PoolPairSnapshotJson.parse("\"\\u00zz\""));
  }
}
