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

import org.junit.jupiter.api.Test;

/**
 * {@link Mux#quietTermination} — which terminated mux connections are routine churn (suppressed)
 * versus diagnostically interesting (logged). The wrong-network refusal is still counted in the
 * ProtocolViolationLog (#53); this only governs the redundant per-connection one-liner.
 */
final class MuxQuietTerminationTest {

  @Test
  void neverSpokeScanIsQuiet() {
    // sdus == 0: a port scan / HTTP probe / TCP-connect-then-silence — quiet however it closed.
    assertTrue(Mux.quietTermination(0, true));
    assertTrue(Mux.quietTermination(0, false));
  }

  @Test
  void handshakeOnlyLocalRefusalIsQuiet() {
    // sdus == 1 + LOCAL: we refused a wrong-network / capability-probe dial after just the
    // handshake frame, before any mini-protocol ran — the bulk of the inbound churn noise.
    assertTrue(Mux.quietTermination(1, true));
  }

  @Test
  void handshakeOnlyPeerDropStillLogs() {
    // sdus == 1 but the PEER closed (not our refusal) — keep it; not the local-refusal probe pattern.
    assertFalse(Mux.quietTermination(1, false));
  }

  @Test
  void aRealConversationAlwaysLogs() {
    // sdus > 1: it proposed, we accepted, it spoke a mini-protocol — a real peer. Always logged,
    // whoever closed it (a relay drop mid-catch-up is exactly what the drop one-liner exists for).
    assertFalse(Mux.quietTermination(2, true));
    assertFalse(Mux.quietTermination(2, false));
    assertFalse(Mux.quietTermination(100, true));
  }
}
