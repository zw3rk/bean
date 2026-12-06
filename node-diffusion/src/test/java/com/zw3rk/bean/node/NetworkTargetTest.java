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

/** CN67: a network magic is a Word32; a spec outside {@code 0..4294967295} is refused. */
final class NetworkTargetTest {

  /** (+) the Word32 boundaries are accepted. */
  @Test
  void word32BoundariesAreAccepted() {
    assertEquals(0L, NetworkTarget.fromSpec("127.0.0.1:3001:0").magic());
    assertEquals(4_294_967_295L, NetworkTarget.fromSpec("127.0.0.1:3001:4294967295").magic());
    assertEquals(42L, NetworkTarget.fromSpec("peerless:42").magic());
    assertEquals(764_824_073L, NetworkTarget.resolve("mainnet").magic());
  }

  /** (-) and regression: 2^32 and -1 are refused for both spec forms and the constructor. */
  @Test
  void magicOutsideWord32IsRefused() {
    assertThrows(
        IllegalArgumentException.class, () -> NetworkTarget.fromSpec("127.0.0.1:3001:4294967296"));
    assertThrows(
        IllegalArgumentException.class, () -> NetworkTarget.fromSpec("127.0.0.1:3001:-1"));
    assertThrows(IllegalArgumentException.class, () -> NetworkTarget.fromSpec("peerless:4294967296"));
    assertThrows(IllegalArgumentException.class, () -> new NetworkTarget("h", 1, -1L));
  }
}
