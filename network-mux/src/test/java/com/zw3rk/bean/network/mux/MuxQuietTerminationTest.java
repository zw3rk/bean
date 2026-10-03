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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * {@link Mux#quietTermination} — which terminated mux connections are routine churn (suppressed)
 * versus diagnostically interesting (logged). The wrong-network refusal is still counted in the
 * ProtocolViolationLog (#53); this only governs the redundant per-connection one-liner.
 */
final class MuxQuietTerminationTest {

  /** An ordinary N2N bearer: not the N2C server's one-shot-client path. */
  private static final boolean N2N = false;

  /** The N2C server's bearer, whose clients query once and exit. */
  private static final boolean LOCAL_CLIENT = true;

  /** A close that was not a peer EOF on a frame boundary (a reset, a local close, a truncation). */
  private static final boolean ANY_CLOSE = false;

  /** A peer EOF that landed exactly on an SDU frame boundary — nothing half-read. */
  private static final boolean IDLE_EOF = true;

  @Test
  void neverSpokeScanIsQuiet() {
    // sdus == 0: a port scan / HTTP probe / TCP-connect-then-silence — quiet however it closed.
    assertTrue(Mux.quietTermination(0, true, N2N, ANY_CLOSE));
    assertTrue(Mux.quietTermination(0, false, N2N, ANY_CLOSE));
  }

  @Test
  void handshakeOnlyLocalRefusalIsQuiet() {
    // sdus == 1 + LOCAL: we refused a wrong-network / capability-probe dial after just the
    // handshake frame, before any mini-protocol ran — the bulk of the inbound churn noise.
    assertTrue(Mux.quietTermination(1, true, N2N, ANY_CLOSE));
  }

  @Test
  void handshakeOnlyPeerDropStillLogs() {
    // sdus == 1 but the PEER closed (not our refusal) — keep it; not the local-refusal probe
    // pattern.
    assertFalse(Mux.quietTermination(1, false, N2N, ANY_CLOSE));
  }

  @Test
  @DisplayName("a local one-shot client that finished and hung up is routine, not a fault")
  void localClientIdleCloseIsQuiet() {
    // Every N2C session ends this way: the tool acquires, queries, releases, closes. Warning per
    // connection is what buried the leios producer's log -- 238k of 264k lines in two hours from a
    // single 33 query/s poller.
    assertTrue(Mux.quietTermination(4, false, LOCAL_CLIENT, IDLE_EOF));
    assertTrue(Mux.quietTermination(100, false, LOCAL_CLIENT, IDLE_EOF));
  }

  @Test
  @DisplayName("a local client that died MID-FRAME still logs")
  void localClientTruncatedCloseStillLogs() {
    // read > 0 when the EOF arrived => a truncated SDU. That is abnormal however local the client
    // is, and suppressing it would be the over-correction this change must not make.
    assertFalse(Mux.quietTermination(4, false, LOCAL_CLIENT, ANY_CLOSE));
  }

  @Test
  @DisplayName("an N2N peer's frame-boundary EOF is UNAFFECTED — it still logs")
  void n2nIdleCloseStillLogs() {
    // The suppression is scoped to the N2C server's bearer. A relay dropping us on a frame
    // boundary mid-catch-up is exactly what the drop one-liner exists for.
    assertFalse(Mux.quietTermination(4, false, N2N, IDLE_EOF));
  }

  @Test
  void aRealConversationAlwaysLogs() {
    // sdus > 1: it proposed, we accepted, it spoke a mini-protocol — a real peer. Always logged,
    // whoever closed it (a relay drop mid-catch-up is exactly what the drop one-liner exists for).
    assertFalse(Mux.quietTermination(2, true, N2N, ANY_CLOSE));
    assertFalse(Mux.quietTermination(2, false, N2N, ANY_CLOSE));
    assertFalse(Mux.quietTermination(100, true, N2N, ANY_CLOSE));
  }
}
