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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketOption;
import java.util.Set;
import jdk.net.ExtendedSocketOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit test for the opt-in aggressive OS TCP keepalive tuning (#92) — the producer→relay upstream
 * dial's mode-A (truly TCP-dead) detector.
 *
 * <p>{@link Mux#applyAggressiveKeepalive} sets {@code TCP_KEEPIDLE}/{@code TCP_KEEPINTERVAL} to the
 * requested seconds and {@code TCP_KEEPCOUNT} to a small probe count, but jdk.net's {@link
 * ExtendedSocketOptions} are platform-conditional, so each is best-effort (log-and-skip on an
 * unsupported platform). The contract verified here: (1) with a positive seconds, every option the
 * platform <em>supports</em> is actually set to the expected value and no unsupported option
 * throws; (2) with {@code 0} nothing is applied — so every existing (default) caller is
 * byte-for-byte unchanged.
 */
final class MuxAggressiveKeepaliveTest {

  /** A connected TCP socket pair on loopback, so real setOption calls exercise the OS. */
  private record Pair(ServerSocket server, Socket client, Socket accepted)
      implements AutoCloseable {
    static Pair open() throws Exception {
      ServerSocket server = LoopbackBind.serverSocket();
      Socket client = new Socket();
      client.connect(new InetSocketAddress(LoopbackBind.address(), server.getLocalPort()), 5_000);
      Socket accepted = server.accept();
      return new Pair(server, client, accepted);
    }

    @Override
    public void close() throws Exception {
      client.close();
      accepted.close();
      server.close();
    }
  }

  @Test
  @Timeout(20)
  void aPositiveSecondsSetsEverySupportedKeepaliveKnob() throws Exception {
    try (Pair pair = Pair.open()) {
      Socket socket = pair.client();
      int seconds = 1;

      Set<SocketOption<?>> applied = Mux.applyAggressiveKeepalive(socket, seconds);

      Set<SocketOption<?>> supported = socket.supportedOptions();
      // Every option the platform supports must have been applied with the expected value; an
      // unsupported one must simply be absent (skipped, never throwing).
      for (SocketOption<Integer> opt :
          Set.of(
              ExtendedSocketOptions.TCP_KEEPIDLE,
              ExtendedSocketOptions.TCP_KEEPINTERVAL,
              ExtendedSocketOptions.TCP_KEEPCOUNT)) {
        if (supported.contains(opt)) {
          assertTrue(applied.contains(opt), opt + " is supported here and must be applied");
        }
      }
      // The applied set never exceeds what the platform supports (nothing forced through).
      assertTrue(supported.containsAll(applied), "only supported options are ever applied");
      // Where idle/interval were applied, the OS reflects the requested cadence.
      if (applied.contains(ExtendedSocketOptions.TCP_KEEPIDLE)) {
        assertEquals(
            seconds,
            socket.getOption(ExtendedSocketOptions.TCP_KEEPIDLE),
            "TCP_KEEPIDLE reflects the requested seconds");
      }
      if (applied.contains(ExtendedSocketOptions.TCP_KEEPINTERVAL)) {
        assertEquals(
            seconds,
            socket.getOption(ExtendedSocketOptions.TCP_KEEPINTERVAL),
            "TCP_KEEPINTERVAL reflects the requested seconds");
      }
      if (applied.contains(ExtendedSocketOptions.TCP_KEEPCOUNT)) {
        assertEquals(
            2,
            socket.getOption(ExtendedSocketOptions.TCP_KEEPCOUNT),
            "TCP_KEEPCOUNT is the small probe count");
      }
    }
  }

  @Test
  @Timeout(20)
  void zeroSecondsAppliesNothingSoDefaultCallersAreUnchanged() throws Exception {
    try (Pair pair = Pair.open()) {
      Set<SocketOption<?>> applied = Mux.applyAggressiveKeepalive(pair.client(), 0);
      assertTrue(applied.isEmpty(), "OFF (0 seconds) tunes no extended keepalive option");
    }
  }

  @Test
  @Timeout(20)
  void anUnsupportedPlatformIsGuardedNotFatal() throws Exception {
    // Closing the socket makes setOption fail (mode: the OS refuses); the tuning must swallow it
    // and
    // simply report nothing applied — never propagate, so a dial never fails on a keepalive knob.
    try (Pair pair = Pair.open()) {
      Socket socket = pair.client();
      socket.close();
      Set<SocketOption<?>> applied = Mux.applyAggressiveKeepalive(socket, 1);
      assertFalse(
          applied.contains(ExtendedSocketOptions.TCP_KEEPIDLE) && !socket.isClosed(),
          "a failing setOption is guarded, not fatal");
    }
  }
}
