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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** The from-genesis soak fails unjudged outcomes on their own count, above a threshold. */
final class GenesisReplayUnjudgedGateTest {

  @Test
  void unjudgedFailsOnItsOwnCountWhenItExceedsTheMax() {
    assertFalse(GenesisReplayMain.runFailed(0, 0, 1, Long.MAX_VALUE));
    assertFalse(GenesisReplayMain.runFailed(0, 0, 1, 1));
    assertFalse(GenesisReplayMain.runFailed(0, 0, 0, 0));
    assertTrue(GenesisReplayMain.runFailed(0, 0, 2, 1));
    assertTrue(GenesisReplayMain.runFailed(0, 0, 1, 0));
    assertTrue(GenesisReplayMain.runFailed(0, 1, 0, Long.MAX_VALUE));
    assertTrue(GenesisReplayMain.runFailed(3, 0, 0, Long.MAX_VALUE));
  }
}
