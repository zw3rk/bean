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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.Test;

final class PeerHmacTest {

  private static final byte[] KEY = "daily-secret".getBytes();

  @Test
  void deterministicForSameInputs() {
    assertEquals(
        PeerHmac.of(KEY, "1.2.3.4", 3001, 2), PeerHmac.of(KEY, "1.2.3.4", 3001, 2));
  }

  @Test
  void hidesTheRawAddress() {
    String hmac = PeerHmac.of(KEY, "203.0.113.7", 3001, 764824073L);
    assertFalse(hmac.contains("203.0.113.7"), "raw IP must not leak into the hmac");
    assertEquals(64, hmac.length(), "HMAC-SHA256 is 32 bytes = 64 hex chars");
  }

  @Test
  void differsByAddressPortKeyAndMagic() {
    String base = PeerHmac.of(KEY, "1.2.3.4", 3001, 2);
    assertNotEquals(base, PeerHmac.of(KEY, "1.2.3.5", 3001, 2)); // different ip
    assertNotEquals(base, PeerHmac.of(KEY, "1.2.3.4", 3002, 2)); // different port
    assertNotEquals(base, PeerHmac.of(KEY, "1.2.3.4", 3001, 1)); // different magic
    assertNotEquals(base, PeerHmac.of("other-key".getBytes(), "1.2.3.4", 3001, 2)); // diff key
  }
}
