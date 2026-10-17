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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.OutputStream;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression test for {@code Z-PROXYIPCAP} ({@code IF-MUX-2}): when {@link RelayServer} has {@code
 * expectProxyHeader} enabled and receives connections from a trusted forwarder carrying a {@link
 * ProxyProtocolHeader.Proxied} header with external client IP {@code 203.0.113.9}, the per-IP
 * connection cap ({@link RelayServer#MAX_CONNECTIONS_PER_IP}) is tracked against the proxied client
 * IP even when {@code forwardedInbound} is {@code true}, counting over-cap events in {@link
 * RelayServer#proxiedPerIpOverCapCount()} by default (shadow mode) and refusing the 33rd connection
 * when {@link RelayServer#enforceProxiedPerIpCap(boolean)} is enabled.
 */
final class Regression_z_handshaketmo_proxy_per_ip_cap {

  private static final long MAGIC = 2L;

  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static byte[] proxyV2Ipv4(byte[] srcIp, int srcPort, int dstPort) {
    byte[] header = new byte[12 + 4 + 12];
    System.arraycopy(ProxyProtocolHeader.V2_SIGNATURE, 0, header, 0, 12);
    header[12] = 0x21; // version 2, PROXY command
    header[13] = 0x11; // AF_INET, STREAM
    header[14] = 0x00;
    header[15] = 0x0C; // 12-byte IPv4 address block
    System.arraycopy(srcIp, 0, header, 16, 4);
    header[20] = 10;
    header[21] = 0;
    header[22] = 0;
    header[23] = 1;
    header[24] = (byte) (srcPort >>> 8);
    header[25] = (byte) srcPort;
    header[26] = (byte) (dstPort >>> 8);
    header[27] = (byte) dstPort;
    return header;
  }

  private static boolean await(BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() > deadline) {
        return false;
      }
      Thread.sleep(20);
    }
    return true;
  }

  @Test
  @Timeout(30)
  void thirtyThirdConcurrentProxiedConnectionFromSameExternalIpIsCountedAndRejectedWhenEnforced()
      throws Exception {
    byte[] attackerIp = {(byte) 203, 0, 113, 9};
    List<Socket> held = new ArrayList<>();
    try (RelayServer relay =
        LoopbackBind.relay(
            MAGIC,
            emptyReader(),
            null,
            (base, peer) -> base,
            peer -> {},
            peer -> {},
            RelayServer.MAX_CONNECTIONS,
            true,
            true)) {
      relay.handshakeTimeoutMillis(60_000);
      relay.handshakeDeadlineMillis(0);
      relay.start();
      try {
        for (int i = 0; i < RelayServer.MAX_CONNECTIONS_PER_IP; i++) {
          Socket s = new Socket();
          s.connect(LoopbackBind.address(relay.port()), 5_000);
          s.setTcpNoDelay(true);
          OutputStream out = s.getOutputStream();
          out.write(proxyV2Ipv4(attackerIp, 40_000 + i, relay.port()));
          out.flush();
          held.add(s);
        }

        assertTrue(
            await(() -> relay.muxPeerLabels().size() == RelayServer.MAX_CONNECTIONS_PER_IP, 10_000),
            "all 32 connections from 203.0.113.9 should reach mux registration");
        assertEquals(0L, relay.proxiedPerIpOverCapCount());
        assertEquals(0L, relay.refusedPerIpCount(), "first 32 connections must not be refused");

        // Default shadow mode: 33rd connection increments proxiedPerIpOverCapCount without
        // refusing.
        try (Socket shadowThirtyThird = new Socket()) {
          shadowThirtyThird.connect(LoopbackBind.address(relay.port()), 5_000);
          shadowThirtyThird.setTcpNoDelay(true);
          OutputStream out = shadowThirtyThird.getOutputStream();
          out.write(proxyV2Ipv4(attackerIp, 49_998, relay.port()));
          out.flush();

          assertTrue(
              await(() -> relay.proxiedPerIpOverCapCount() == 1L, 5_000),
              "shadow mode must count the 33rd proxied connection in proxiedPerIpOverCapCount");
          assertEquals(0L, relay.refusedPerIpCount(), "shadow mode must not refuse the connection");
        }
        assertTrue(
            await(() -> relay.muxPeerLabels().size() == RelayServer.MAX_CONNECTIONS_PER_IP, 5_000),
            "closing the unacquired shadow connection must leave all 32 slots intact");

        // Enforce mode: 33rd concurrent connection from 203.0.113.9 is actively refused.
        relay.enforceProxiedPerIpCap(true);
        try (Socket thirtyThird = new Socket()) {
          thirtyThird.connect(LoopbackBind.address(relay.port()), 5_000);
          thirtyThird.setTcpNoDelay(true);
          OutputStream out = thirtyThird.getOutputStream();
          out.write(proxyV2Ipv4(attackerIp, 49_999, relay.port()));
          out.flush();

          assertTrue(
              await(() -> relay.refusedPerIpCount() == 1L, 5_000),
              "33rd concurrent connection from 203.0.113.9 must be rejected when enforced");
          assertEquals(2L, relay.proxiedPerIpOverCapCount());
          assertEquals(1L, relay.refusedPerIpCount());
        }

        // Closing one held connection must release the proxied IP slot in serve()'s finally block.
        held.remove(0).close();
        assertTrue(
            await(
                () -> relay.muxPeerLabels().size() == RelayServer.MAX_CONNECTIONS_PER_IP - 1,
                5_000),
            "closing one held socket must release its mux and per-IP slot");

        try (Socket replacement = new Socket()) {
          replacement.connect(LoopbackBind.address(relay.port()), 5_000);
          replacement.setTcpNoDelay(true);
          OutputStream out = replacement.getOutputStream();
          out.write(proxyV2Ipv4(attackerIp, 50_000, relay.port()));
          out.flush();

          assertTrue(
              await(
                  () -> relay.muxPeerLabels().size() == RelayServer.MAX_CONNECTIONS_PER_IP, 5_000),
              "after releasing one slot, a new connection from 203.0.113.9 must be admitted");
          assertEquals(
              1L, relay.refusedPerIpCount(), "replacement connection must not increment refusals");
        }
      } finally {
        for (Socket s : held) {
          try {
            s.close();
          } catch (Exception ignored) {
          }
        }
      }
    }
  }
}
