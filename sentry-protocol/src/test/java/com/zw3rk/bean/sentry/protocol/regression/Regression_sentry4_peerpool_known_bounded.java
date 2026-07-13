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
package com.zw3rk.bean.sentry.protocol.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.sentry.protocol.PeerAddress;
import com.zw3rk.bean.sentry.protocol.PeerPool;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * SENTRY-4 (2026-07-13 deep review §E): {@code PeerPool.known} must not grow without bound. The
 * "capped backlog" only bounded the untried {@code queue}; the {@code known} dedup set retained every
 * distinct address ever offered, so a long-running sentry under PeerSharing churn leaked one entry
 * per distinct peer ever seen — dormant in production (the peerselection path bypasses PeerPool) but
 * a real unbounded-growth leak on the legacy path.
 *
 * <p>Here the queue is drained after every offer (so it never fills and can never reject an offer on
 * the queue-cap), and far more distinct addresses are churned through than any sane bound. {@code
 * known} must stay bounded rather than tracking the churn count.
 */
final class Regression_sentry4_peerpool_known_bounded {

  @Test
  void knownStaysBoundedUnderChurn() {
    PeerPool pool = new PeerPool(4); // tiny queue cap
    int distinct = 100_000;
    for (int i = 0; i < distinct; i++) {
      pool.discovered(List.of(new PeerAddress("10." + ((i >> 16) & 0xFF) + "." + ((i >> 8) & 0xFF)
          + "." + (i & 0xFF), 3001)));
      pool.claim(); // drain so the queue never fills and every distinct address is admitted
    }
    // Before the fix knownCount() == distinct (100k). It must instead stay small + bounded.
    assertTrue(
        pool.knownCount() <= 512,
        "known must be bounded, not grow with churn (was " + pool.knownCount() + ")");
  }
}
