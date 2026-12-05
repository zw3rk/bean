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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(15)
final class RelayAuthDeadlineTest {
  @Test
  void responseDeadlineIgnoresOtherChannelTraffic() throws Exception {
    checkDeadline(true);
  }

  @Test
  void challengeDeadlineIgnoresOtherChannelTraffic() throws Exception {
    checkDeadline(false);
  }

  private static void checkDeadline(boolean relaySide) throws Exception {
    var localIn = new PipedInputStream(1 << 16);
    var peerIn = new PipedInputStream(1 << 16);
    try (Mux local = new Mux(new StreamBearer(localIn, new PipedOutputStream(peerIn)));
        Mux peer = new Mux(new StreamBearer(peerIn, new PipedOutputStream(localIn)))) {
      var allowed =
          Set.of(MiniProtocolId.RELAY_UPSTREAM_AUTH.number(), MiniProtocolId.KEEP_ALIVE.number());
      local.allowedProtocols(allowed);
      peer.allowedProtocols(allowed);
      local.start();
      peer.start();
      var auth =
          relaySide
              ? local.channel(MiniProtocolId.RELAY_UPSTREAM_AUTH)
              : local.responderChannel(MiniProtocolId.RELAY_UPSTREAM_AUTH);
      CompletableFuture<MuxException> result = new CompletableFuture<>();
      Thread worker =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      result.complete(
                          assertThrows(
                              MuxException.class,
                              () -> {
                                if (relaySide) {
                                  RelayAuth.challengeAndVerify(auth, new byte[32], 164);
                                } else {
                                  RelayAuth.respond(auth, null, null, 164);
                                }
                              }));
                    } catch (Throwable failure) {
                      result.completeExceptionally(failure);
                    }
                  });
      try {
        if (relaySide) {
          peer.responderChannel(MiniProtocolId.RELAY_UPSTREAM_AUTH)
              .receive(RelayAuth.Challenge::decodeFrom, 1_000_000_000L);
        }
        long deadline = System.nanoTime() + 8_000_000_000L;
        while (!result.isDone() && System.nanoTime() < deadline) {
          peer.channel(MiniProtocolId.KEEP_ALIVE).send(new byte[] {0});
          local
              .responderChannel(MiniProtocolId.KEEP_ALIVE)
              .receive(reader -> reader.readUInt(), 1_000_000_000L);
          Thread.sleep(20);
        }
        assertTrue(result.get(1, TimeUnit.SECONDS).getMessage().contains("timed out"));
        assertFalse(local.isClosed(), "auth must expire independently of bearer liveness");
      } finally {
        local.close();
        worker.interrupt();
        worker.join(2_000);
      }
    }
  }
}
