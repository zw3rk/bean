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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.Socket;
import org.junit.jupiter.api.Test;

/** The helper binds loopback only, and the address it reports is the one a client can dial. */
class LoopbackBindTest {

  @Test
  void theListenerIsBoundToLoopbackAndTheReportedAddressIsDialable() throws Exception {
    try (var server = LoopbackBind.serverSocket()) {
      assertTrue(server.getInetAddress().isLoopbackAddress(), "bound to a loopback address");
      assertEquals(LoopbackBind.address(), server.getInetAddress(), "the reported address");
      assertEquals(LoopbackBind.host(), server.getInetAddress().getHostAddress());
      try (Socket client = new Socket(LoopbackBind.host(), server.getLocalPort());
          Socket accepted = server.accept()) {
        assertEquals(client.getLocalPort(), accepted.getPort(), "the dial reached this listener");
      }
    }
  }
}
