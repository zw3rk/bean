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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * A2.3 of the de-static plan: {@code warnOnStalledTxIngest} moved from a static method reading
 * {@link TxIngestActivity#shared()} to an instance method reading an injected registry, so {@link
 * MultiPeerFollower} is no longer forced through the process-wide singleton. Its decision — whether
 * some session has gone quiet past the notice window, and the line to log if so — is extracted to
 * the pure, package-private {@code describeStalledIngest}, tested here over a virtual clock (the
 * same technique as {@code TxIngestActivityTest}).
 */
final class MultiPeerFollowerTxIngestWatchdogTest {

  private static final long SECOND = 1_000_000_000L;
  private static final long NOTICE_MILLIS = 120_000; // matches TX_INGEST_NOTICE_MILLIS

  private final AtomicLong clock = new AtomicLong(1_000 * SECOND);
  private final TxIngestActivity activity = new TxIngestActivity(clock::get);

  private void advance(long seconds) {
    clock.addAndGet(seconds * SECOND);
  }

  @Test
  void aHealthyNodeWithNoSessionsIsSilent() {
    assertNull(MultiPeerFollower.describeStalledIngest(activity, NOTICE_MILLIS));
  }

  @Test
  void aFreshlyFedSessionIsSilent() {
    try (TxIngestActivity.Session s = activity.open("in/20.0.0.11:3000")) {
      s.noteOffer(1);
      assertNull(MultiPeerFollower.describeStalledIngest(activity, NOTICE_MILLIS));
    }
  }

  @Test
  void aSessionSilentPastTheNoticeWindowProducesTheWarningLine() {
    try (TxIngestActivity.Session s = activity.open("in/20.0.0.11:3000")) {
      s.noteOffer(1);
      advance(121); // just past the 120s notice window
      String line = MultiPeerFollower.describeStalledIngest(activity, NOTICE_MILLIS);
      assertTrue(line != null && line.contains("1 of 1 peer(s)"), line);
    }
  }

  @Test
  void onlyTheStalledSessionsAreCountedAmongSeveral() {
    try (TxIngestActivity.Session stalled = activity.open("in/20.0.0.11:3000");
        TxIngestActivity.Session fresh = activity.open("in/20.0.0.12:3000")) {
      stalled.noteOffer(1);
      advance(121);
      fresh.noteOffer(1); // fresh is fed right at this instant — its idle clock resets to 0
      String line = MultiPeerFollower.describeStalledIngest(activity, NOTICE_MILLIS);
      assertTrue(line != null && line.contains("1 of 2 peer(s)"), line);
    }
  }
}
