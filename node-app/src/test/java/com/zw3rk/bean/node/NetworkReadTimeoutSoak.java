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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

/**
 * LIVE soak (manual, opt-in via {@code -Dbean.soak=true}) for the outbound steady-state read
 * timeout ({@link Mux#DEFAULT_READ_TIMEOUT_MILLIS}, G8 hardening): follow a real relay at the tip —
 * the idle-prone scenario — for well past the 135 s timeout, with keep-alive every 20 s on its own
 * thread exactly as {@code NodeFollower} runs it. The connection must NOT be torn down: a healthy
 * idle follow receives keep-alive traffic every ~20 s, so the per-read timeout never approaches 135
 * s regardless of how sparse block production is. Skipped by default (hits an external relay); run
 * with {@code -Dbean.soak=true [-Dbean.soak.network=preview] [-Dbean.soak.minutes=6]}.
 */
final class NetworkReadTimeoutSoak {

  @Test
  @EnabledIfSystemProperty(named = "bean.soak", matches = "true")
  void healthyTipFollowSurvivesPastTheReadTimeout() throws InterruptedException {
    String network = System.getProperty("bean.soak.network", "preview");
    long minutes = Long.getLong("bean.soak.minutes", 6L);
    NetworkTarget target = NetworkTarget.resolve(network);

    try (Mux mux =
        Mux.connectTcp(target.host(), target.port(), 10_000)) { // default 135s read timeout
      HandshakeResult hs =
          HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), target.magic());
      assertInstanceOf(HandshakeResult.Accepted.class, hs, "handshake must be accepted");

      // Keep-alive every 20 s on its own virtual thread — the cadence NodeFollower uses, and the
      // reason the read timeout cannot false-trip an idle-at-tip connection.
      AtomicBoolean running = new AtomicBoolean(true);
      KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
      Thread ka =
          Thread.ofVirtual()
              .start(
                  () -> {
                    while (running.get()) {
                      try {
                        keepAlive.probe(0x1234);
                        Thread.sleep(20_000);
                      } catch (RuntimeException | InterruptedException stop) {
                        return;
                      }
                    }
                  });

      ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
      // Learn the relay's tip from the first reply, then intersect there so we idle at the tip.
      Tip tip = tipOf(cs.requestNext());
      cs.findIntersect(List.of(tip.point()));

      long end = System.currentTimeMillis() + minutes * 60_000L;
      int rolls = 0;
      long lastLog = System.currentTimeMillis();
      while (System.currentTimeMillis() < end) {
        // Blocks (through AwaitReply) until the next block at the tip; if the read timeout falsely
        // fired this would throw a MuxException and fail the soak.
        ChainSyncMessage m = cs.requestNext();
        if (m instanceof ChainSyncMessage.RollForward) {
          rolls++;
        }
        if (System.currentTimeMillis() - lastLog > 30_000) {
          System.out.printf(
              "[soak] alive %ds, %d rollforwards, no read-timeout drop%n",
              (System.currentTimeMillis() - (end - minutes * 60_000L)) / 1000, rolls);
          lastLog = System.currentTimeMillis();
        }
      }
      running.set(false);
      ka.interrupt();
      System.out.printf(
          "[soak] PASS: %s tip-follow survived %d min (%d rollforwards), no read-timeout"
              + " false-drop%n",
          network, minutes, rolls);
    }
  }

  private static Tip tipOf(ChainSyncMessage m) {
    return switch (m) {
      case ChainSyncMessage.RollForward f -> f.tip();
      case ChainSyncMessage.RollBackward b -> b.tip();
      case ChainSyncMessage.IntersectFound f -> f.tip();
      default -> throw new IllegalStateException("expected a tip-bearing reply, got " + m);
    };
  }
}
