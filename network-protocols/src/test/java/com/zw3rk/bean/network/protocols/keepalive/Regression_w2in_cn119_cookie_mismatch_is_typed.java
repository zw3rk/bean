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
package com.zw3rk.bean.network.protocols.keepalive;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** CN119: a cookie mismatch is the typed {@link KeepAliveCookieMismatchException}. */
final class Regression_w2in_cn119_cookie_mismatch_is_typed {

  private static int probeAgainst(int cookie, int echo) throws Exception {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    try {
      clientMux.start();
      serverMux.start();
      Thread.ofVirtual()
          .start(
              () -> {
                var ch = serverMux.responderChannel(MiniProtocolId.KEEP_ALIVE);
                ch.receive(KeepAlive::decodeRequest);
                ch.send(KeepAlive.response(echo));
              });
      return new KeepAliveClient(clientMux.channel(MiniProtocolId.KEEP_ALIVE)).probe(cookie);
    } finally {
      clientMux.close();
      serverMux.close();
    }
  }

  @Test
  @Timeout(15)
  void mismatchCarriesBothCookies() {
    // (-) and CN119 regression
    KeepAliveCookieMismatchException e =
        assertThrows(KeepAliveCookieMismatchException.class, () -> probeAgainst(0x1234, 0x1235));
    assertEquals(0x1234, e.sent());
    assertEquals(0x1235, e.echoed());
    assertEquals("keep-alive cookie mismatch: sent 4660, got 4661", e.getMessage());
  }

  @Test
  @Timeout(15)
  void matchingEchoStillReturnsTheCookie() throws Exception {
    // (+)
    assertEquals(0x1234, probeAgainst(0x1234, 0x1234));
  }
}
