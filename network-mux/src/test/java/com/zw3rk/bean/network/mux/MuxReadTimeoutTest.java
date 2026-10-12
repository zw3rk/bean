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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The outbound steady-state read timeout (network hardening): an upstream that goes silently dead
 * (no FIN, no data) is torn down by the application-level read timeout so the follow loop can
 * reconnect, rather than pinning the mux-ingress thread until OS {@code SO_KEEPALIVE} (≈2 h) fires.
 * The live no-false-drop guarantee on a healthy follow is confirmed separately by the soak; here we
 * verify the teardown mechanism with a short timeout.
 */
final class MuxReadTimeoutTest {

  @Test
  @Timeout(15)
  void aSilentUpstreamIsTornDownAfterTheReadTimeout() throws IOException, InterruptedException {
    try (ServerSocket server = LoopbackBind.serverSocket()) {
      // Accept the connection but send nothing — the silent/half-dead upstream.
      Thread.ofVirtual()
          .start(
              () -> {
                try (Socket s = server.accept()) {
                  s.getInputStream().read(); // block until the client tears us down (EOF)
                } catch (IOException ignored) {
                  // peer closed
                }
              });

      Mux mux =
          Mux.connectTcp(
              LoopbackBind.host(), server.getLocalPort(), 2_000, 300); // 300 ms read timeout
      MuxChannel channel = mux.channel(MiniProtocolId.HANDSHAKE);

      long deadline = System.currentTimeMillis() + 5_000;
      while (channel.isOpen() && System.currentTimeMillis() < deadline) {
        Thread.sleep(50);
      }
      assertFalse(
          channel.isOpen(),
          "a silent upstream must be torn down after the read timeout (so the follow reconnects)");
      mux.close();
    }
  }

  @Test
  void zeroByteReadsAreBounded() {
    InputStream zeroReadStream =
        new InputStream() {
          @Override
          public int read(byte[] b, int off, int len) {
            return 0;
          }

          @Override
          public int read() {
            return 0;
          }
        };
    StreamBearer bearer = new StreamBearer(zeroReadStream, new ByteArrayOutputStream());

    assertThrows(MuxException.class, () -> bearer.readFully(new byte[1], 0, 1));
  }
}
