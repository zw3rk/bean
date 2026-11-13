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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A push whose ack never comes while the session stays up must close the backhaul (so the serve
 * loop logs and redials), not end the push thread silently and leave push dead on a live link.
 */
final class RelayBlockPushLateAckTest {

  @Test
  @Timeout(30)
  void aMissingAckOnALiveSessionClosesTheLink() throws Exception {
    // Loopback TCP rather than pipes: PipedInputStream fails with "write end dead" once the
    // writing thread idles out, which would tear the mux down for a reason unrelated to the test.
    var loopback = java.net.InetAddress.getLoopbackAddress();
    java.net.ServerSocket server = new java.net.ServerSocket(0, 1, loopback);
    java.net.Socket sa = new java.net.Socket(loopback, server.getLocalPort());
    java.net.Socket sb = server.accept();
    server.close();
    Mux muxA = new Mux(new StreamBearer(sa.getInputStream(), sa.getOutputStream()));
    Mux muxB = new Mux(new StreamBearer(sb.getInputStream(), sb.getOutputStream()));
    // The relay-push id is outside a bare mux's default id range; admit it on both ends.
    var admit = java.util.Set.of(MiniProtocolId.RELAY_BLOCK_PUSH.number());
    muxA.allowedProtocols(admit);
    muxB.allowedProtocols(admit);
    muxA.start();
    muxB.start();
    // The relay keeps the bearer open and buffers the push without ever decoding or acking it.
    muxB.responderChannel(MiniProtocolId.RELAY_BLOCK_PUSH);
    RelayBlockPushClient.BlockSource source =
        new RelayBlockPushClient.BlockSource() {
          @Override
          public long currentVersion() {
            return 0;
          }

          @Override
          public Optional<Next> awaitNext(long afterVersion, Duration timeout) {
            return afterVersion < 1
                ? Optional.of(new Next(1, new byte[] {(byte) 0x80}, new byte[] {(byte) 0x80}))
                : Optional.empty();
          }
        };
    AtomicBoolean closed = new AtomicBoolean();
    try {
      RelayBlockPushClient client =
          new RelayBlockPushClient(
              muxA.channel(MiniProtocolId.RELAY_BLOCK_PUSH),
              source,
              () -> true,
              () -> {
                closed.set(true);
                muxA.close();
              });
      client.run();
      assertTrue(closed.get(), "the late-ack path closes the backhaul so it is redialed");
      org.junit.jupiter.api.Assertions.assertEquals(1, client.pushedCount());
      org.junit.jupiter.api.Assertions.assertEquals(0, client.ackedCount(), "deadline: no ack");
      org.junit.jupiter.api.Assertions.assertEquals(0, client.nackedCount(), "deadline: no nack");
    } finally {
      muxA.close();
      muxB.close();
    }
  }
}
