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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * E18 (d): the push client counts a reply as acked only when the relay's {@code accepted} verdict
 * is true. A reply of false is a nack (the relay answered but did not take the block).
 */
final class RelayBlockPushAckVerdictTest {

  @Test
  @Timeout(30)
  void onlyAnAcceptedReplyCountsAsAcked() throws Exception {
    var loopback = java.net.InetAddress.getLoopbackAddress();
    java.net.ServerSocket server = new java.net.ServerSocket(0, 1, loopback);
    java.net.Socket sa = new java.net.Socket(loopback, server.getLocalPort());
    java.net.Socket sb = server.accept();
    server.close();
    Mux muxA = new Mux(new StreamBearer(sa.getInputStream(), sa.getOutputStream()));
    Mux muxB = new Mux(new StreamBearer(sb.getInputStream(), sb.getOutputStream()));
    var admit = java.util.Set.of(MiniProtocolId.RELAY_BLOCK_PUSH.number());
    muxA.allowedProtocols(admit);
    muxB.allowedProtocols(admit);
    muxA.start();
    muxB.start();
    // The relay answers push 1 with accepted=true, push 2 with false, push 3 with false.
    boolean[] verdicts = {true, false, false};
    MuxChannel relay = muxB.responderChannel(MiniProtocolId.RELAY_BLOCK_PUSH);
    Thread relayThread =
        Thread.ofVirtual()
            .start(
                () -> {
                  for (boolean verdict : verdicts) {
                    relay.receive(RelayBlockPush::decodeRequest);
                    relay.send(RelayBlockPush.ack(verdict));
                  }
                });
    AtomicInteger served = new AtomicInteger();
    RelayBlockPushClient.BlockSource source =
        new RelayBlockPushClient.BlockSource() {
          @Override
          public long currentVersion() {
            return 0;
          }

          @Override
          public Optional<Next> awaitNext(long afterVersion, Duration timeout) {
            if (afterVersion < verdicts.length) {
              served.incrementAndGet();
              return Optional.of(
                  new Next(afterVersion + 1, new byte[] {(byte) 0x80}, new byte[] {(byte) 0x80}));
            }
            return Optional.empty();
          }
        };
    try {
      RelayBlockPushClient client =
          new RelayBlockPushClient(
              muxA.channel(MiniProtocolId.RELAY_BLOCK_PUSH),
              source,
              () -> served.get() < verdicts.length || relayThread.isAlive());
      client.run();
      assertEquals(3, client.pushedCount());
      assertEquals(1, client.ackedCount(), "only the accepted=true reply is an ack");
      assertEquals(2, client.nackedCount(), "accepted=false replies are nacks, not acks");
    } finally {
      muxA.close();
      muxB.close();
    }
  }
}
