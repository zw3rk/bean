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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import org.junit.jupiter.api.Test;

/** {@code mithril-download --artifact <hash>}: only a 64-hex hash reaches the aggregator URL. */
final class MithrilAggregatorClientArtifactHashTest {

  private static final String REAL =
      "0f963ae2152df16c45553c41741b48456ecf033b0d50f846c97d64046750ed4e";

  @Test
  void aRealArtifactHashIsAccepted() {
    assertTrue(MithrilAggregatorClient.isArtifactHash(REAL));
  }

  @Test
  void anythingElseIsRefusedBeforeAnyRequest() {
    assertFalse(MithrilAggregatorClient.isArtifactHash(null));
    assertFalse(MithrilAggregatorClient.isArtifactHash(REAL.substring(1)));
    assertFalse(MithrilAggregatorClient.isArtifactHash("../" + REAL.substring(3)));
    assertFalse(MithrilAggregatorClient.isArtifactHash(REAL.substring(1) + "g"));
    MithrilAggregatorClient c = new MithrilAggregatorClient("http://127.0.0.1:9/aggregator");
    assertThrows(IOException.class, () -> c.cardanoDatabaseArtifact("../epoch-settings"));
  }
}
