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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import org.junit.jupiter.api.Test;

/** The inbound facade speaks W36 until the caller that knows the generation says otherwise. */
final class InboundN2nListenerW42WireTest {

  @Test
  void theFacadeDefaultsToW36AndCanBePointedAtW42() {
    InboundN2nListener.Settings settings =
        new InboundN2nListener.Settings(0, 2, 1, false, false, false, true, 32);
    assertEquals(InboundN2nListener.LeiosWire.W36, settings.leiosWire());
    assertEquals(
        InboundN2nListener.LeiosWire.W42,
        settings.withLeiosWire(InboundN2nListener.LeiosWire.W42).leiosWire());
    assertEquals(InboundN2nListener.LeiosWire.W36, settings.leiosWire());
    assertEquals(WireGeneration.W36, settings.leiosWire().limits());
    assertEquals(
        WireGeneration.W42,
        settings.withLeiosWire(InboundN2nListener.LeiosWire.W42).leiosWire().limits());
  }
}
