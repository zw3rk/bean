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

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * AD52: arbitrates the N2C handshake watchdog against the handshake thread. The watchdog may close
 * the channel only when the handshake has neither returned nor already been settled; a handshake
 * that returned as the timeout expired is never closed under the client.
 */
final class HandshakeTimeoutArbiter {

  private final AtomicBoolean returned = new AtomicBoolean(false);
  private final AtomicBoolean settled = new AtomicBoolean(false);

  /** The handshake call has returned (accepted or refused). Call immediately after it returns. */
  void handshakeReturned() {
    returned.set(true);
  }

  /** Settle from the handshake side; true when the watchdog had not already fired. */
  boolean settleFromHandshake() {
    return settled.compareAndSet(false, true);
  }

  /** The timeout expired: true when the watchdog may close the channel. */
  boolean timeoutMayClose() {
    return !returned.get() && settled.compareAndSet(false, true);
  }
}
