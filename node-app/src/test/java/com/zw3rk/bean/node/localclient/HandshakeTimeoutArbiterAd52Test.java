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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** AD52: the watchdog never closes a handshake that has already returned. */
final class HandshakeTimeoutArbiterAd52Test {

  /** (+) a handshake that never returns is closed by the timeout. */
  @Test
  void ad52TimeoutClosesAStuckHandshake() {
    HandshakeTimeoutArbiter a = new HandshakeTimeoutArbiter();
    assertTrue(a.timeoutMayClose());
    assertFalse(a.settleFromHandshake(), "the watchdog already settled it");
  }

  /** (-) and regression AD52: the timeout firing as respond() returned does not close it. */
  @Test
  void ad52TimeoutAfterTheHandshakeReturnedDoesNotClose() {
    HandshakeTimeoutArbiter a = new HandshakeTimeoutArbiter();
    a.handshakeReturned(); // respond() returned; the finally-CAS has not run yet
    assertFalse(a.timeoutMayClose(), "an accepted handshake must not be closed under the client");
    assertTrue(a.settleFromHandshake());
  }

  /** (+) a handshake that settled first also blocks a later timeout. */
  @Test
  void ad52SettledHandshakeBlocksTheTimeout() {
    HandshakeTimeoutArbiter a = new HandshakeTimeoutArbiter();
    a.handshakeReturned();
    assertTrue(a.settleFromHandshake());
    assertFalse(a.timeoutMayClose());
  }
}
