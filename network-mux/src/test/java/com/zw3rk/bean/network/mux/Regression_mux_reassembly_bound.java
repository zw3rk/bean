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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/**
 * Regression for codebase-review finding H-7 — the inbound reassembly buffer grew without bound, so
 * a peer that delivered bytes which never complete a CBOR message (or one oversized message) could
 * drive a remote OOM once we accept untrusted inbound peers. The buffer is now capped and the
 * channel torn down on breach. (Uses a small per-channel cap via the package-private constructor;
 * {@code deliver} only touches the reassembly buffer, so a null mux is fine here.)
 */
final class Regression_mux_reassembly_bound {

  @Test
  void deliveringMoreUndecodedBytesThanTheCapTearsTheChannelDown() {
    MuxChannel channel = new MuxChannel(null, 2, true, 1024);
    assertThrows(
        MuxException.class, () -> channel.deliver(new byte[2048], 0, 2048), "over-cap delivery");
  }

  @Test
  void deliveriesUnderTheCapStillAccumulate() {
    // Two sub-cap deliveries that together stay within the bound must not be rejected.
    MuxChannel channel = new MuxChannel(null, 2, true, 1024);
    assertDoesNotThrow(
        () -> {
          channel.deliver(new byte[400], 0, 400);
          channel.deliver(new byte[400], 0, 400);
        });
  }
}
