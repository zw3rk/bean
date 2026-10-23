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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * NET-15: the N2C accept loop backs off between re-accepts after a failure. Without the fix a
 * persistent {@code accept()} failure (EMFILE/ENFILE) spun the accept thread at full tilt in a
 * tight accept/throw loop; now each cycle costs ~100 ms, mirroring the relay accept path.
 */
final class Regression_net15_n2c_accept_backoff {

  @Test
  @Timeout(15)
  void acceptFailureBacksOffInsteadOfSpinning() throws Exception {
    long startNanos = System.nanoTime();
    NodeToClientServer.backoffOnAcceptFailure();
    long elapsedMillis = (System.nanoTime() - startNanos) / 1_000_000L;
    assertTrue(
        elapsedMillis >= 80,
        "one accept-failure cycle must back off ~100 ms instead of spinning, took "
            + elapsedMillis
            + " ms");
  }
}
