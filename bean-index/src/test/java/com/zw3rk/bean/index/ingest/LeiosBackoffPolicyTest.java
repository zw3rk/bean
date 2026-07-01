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
package com.zw3rk.bean.index.ingest;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** Deterministic tests for {@link LeiosBackoffPolicy}. */
final class LeiosBackoffPolicyTest {

  @Test
  void growsExponentialUntilMaxAndThenCapsDeterministically() {
    LeiosBackoffPolicy policy = new LeiosBackoffPolicy(250L, 700L, 2.0);

    assertEquals(250L, policy.nextDelayMillis());
    assertEquals(500L, policy.nextDelayMillis());
    assertEquals(700L, policy.nextDelayMillis());
    assertEquals(700L, policy.nextDelayMillis());
  }

  @Test
  void resetsToInitialAfterSuccess() {
    LeiosBackoffPolicy policy = new LeiosBackoffPolicy(100L, 1_000L, 2.0);

    policy.nextDelayMillis();
    policy.nextDelayMillis();
    policy.onSuccess();

    assertEquals(100L, policy.nextDelayMillis());
  }

  @Test
  void rejectsInvalidConfiguration() {
    assertThrows(IllegalArgumentException.class, () -> new LeiosBackoffPolicy(-1, 1_000L, 2.0));
    assertThrows(IllegalArgumentException.class, () -> new LeiosBackoffPolicy(1_000L, 500L, 2.0));
    assertThrows(IllegalArgumentException.class, () -> new LeiosBackoffPolicy(100L, 500L, 0.5));
  }
}
