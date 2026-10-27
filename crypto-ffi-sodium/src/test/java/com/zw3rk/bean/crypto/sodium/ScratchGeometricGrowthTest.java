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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * T150: the {@code Scratch.message} buffers in {@link SodiumEd25519} and {@link SodiumVrf} grew by
 * exact need ({@code msgCapacity = need}), so a ramp of message sizes re-allocated on every new
 * maximum. They now grow geometrically ({@code max(need, capacity * 2)}, matching {@code
 * SodiumBlake2b.Scratch.input}).
 */
final class ScratchGeometricGrowthTest {

  @Test
  void ed25519ScratchGrowsGeometrically() {
    SodiumEd25519.Scratch s = new SodiumEd25519.Scratch();
    assertEquals(64, s.msgCapacity);
    s.message(65); // just over the initial 64
    assertEquals(128, s.msgCapacity, "first growth doubles");
    s.message(100); // fits: no reallocation
    assertEquals(128, s.msgCapacity, "a fitting message keeps the buffer");
    s.message(200);
    assertEquals(256, s.msgCapacity, "max(200, 2*128)");
    s.message(300);
    assertEquals(512, s.msgCapacity, "max(300, 2*256)");
    s.message(2000);
    assertEquals(2000, s.msgCapacity, "a jump past double takes the need");
    assertTrue(s.message(10).byteSize() >= 10, "the buffer always fits the request");
  }

  @Test
  void vrfScratchGrowsGeometrically() {
    SodiumVrf.Scratch s = new SodiumVrf.Scratch();
    assertEquals(64, s.msgCapacity);
    s.message(65);
    assertEquals(128, s.msgCapacity, "first growth doubles");
    s.message(129);
    assertEquals(256, s.msgCapacity, "max(129, 2*128)");
    s.message(256); // exactly fits: no reallocation
    assertEquals(256, s.msgCapacity, "an exactly-fitting message keeps the buffer");
    assertTrue(s.message(1).byteSize() >= 1, "empty-ish messages stay valid pointers");
  }
}
