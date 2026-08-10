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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** H-10 guard: rollback storage must cover one maximum supported Leios EB closure. */
final class Regression_adversarial_h10_drained_capacity {

  private static final int MAX_SUPPORTED_EB_REFERENCES = 13_888;

  @Test
  void drainedRollbackBufferCoversOneMaximumEbAndRemainsBounded() {
    assertTrue(
        Mempool.MAX_DRAINED >= MAX_SUPPORTED_EB_REFERENCES,
        "one maximum EB must not evict its own rollback re-admission entries");
    assertTrue(Mempool.MAX_DRAINED <= 2 * MAX_SUPPORTED_EB_REFERENCES, "retention stays bounded");
  }
}
