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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

/** {@link NetworkTarget} resolution: the named networks and the {@code host:port:magic} override. */
final class NetworkTargetTest {

  @Test
  void fromSpecParsesHostPortMagic() {
    NetworkTarget t = NetworkTarget.fromSpec("127.0.0.1:3001:42");
    assertEquals("127.0.0.1", t.host());
    assertEquals(3001, t.port());
    assertEquals(42L, t.magic());
  }

  @Test
  void namedNetworksAreUnchanged() {
    assertEquals(2L, NetworkTarget.resolve("preview").magic());
    assertEquals(1L, NetworkTarget.resolve("preprod").magic());
    assertEquals(764824073L, NetworkTarget.resolve("mainnet").magic());
  }

  @Test
  void malformedInputsAreRejected() {
    assertThrows(IllegalArgumentException.class, () -> NetworkTarget.fromSpec("127.0.0.1:3001"));
    assertThrows(IllegalArgumentException.class, () -> NetworkTarget.fromSpec("host:abc:42"));
    assertThrows(IllegalArgumentException.class, () -> NetworkTarget.resolve("devnet"));
  }
}
