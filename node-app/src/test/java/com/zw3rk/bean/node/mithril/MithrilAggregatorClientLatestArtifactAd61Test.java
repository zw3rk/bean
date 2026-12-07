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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** AD61: a hostile listing is an IOException, never a ClassCastException. */
final class MithrilAggregatorClientLatestArtifactAd61Test {

  /** (-) and regression AD61: a non-object first row (and other malformed listings) throw IOException. */
  @Test
  void ad61HostileListingsAreIoExceptions() {
    assertThrows(IOException.class, () -> MithrilAggregatorClient.newestArtifactHash(List.of("x")));
    assertThrows(IOException.class, () -> MithrilAggregatorClient.newestArtifactHash(List.of()));
    assertThrows(IOException.class, () -> MithrilAggregatorClient.newestArtifactHash(Map.of()));
    assertThrows(
        IOException.class,
        () -> MithrilAggregatorClient.newestArtifactHash(List.of(Map.of("hash", 5))));
  }

  /** (+) a well-formed row yields its hash. */
  @Test
  void ad61WellFormedRowResolves() throws IOException {
    assertEquals(
        "abc", MithrilAggregatorClient.newestArtifactHash(List.of(Map.of("hash", "abc"))));
  }
}
