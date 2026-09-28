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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * <b>PROXY-HEADER-INTERRUPTIBLE</b> — the relay's PROXY-header budget interrupts a blocked read.
 *
 * <p>BEAN-AR2-20260818-16 put the header inside the connection's total pre-handshake budget, but
 * {@code ProxyProtocolHeader.parse} checks that budget only <em>before</em> each read. A sender
 * that stops mid-header leaves the read blocked until the per-read {@code SO_TIMEOUT} (10 s in
 * production) fires, and a sender that dribbles one byte just inside each read window is cut only
 * at the first check past the budget, up to one read window late. As N-SDU ({@code c593472d8}) did
 * for the SDU deadline, a watchdog now closes the socket when the budget expires, which ends the
 * blocked read at the budget.
 *
 * <p>Red, before the watchdog: with a 60 s per-read window and a 300 ms budget, both stalled senders
 * below are still connected when the client gives up at 5 s. The relay could not close them before
 * the per-read window, so the result does not depend on timing inside that window.
 *
 * <p>The listener is on loopback, as production inbound is behind the reverse-SSH forward: every
 * peer is {@code 127.0.0.1}.
 */
final class Regression_proxy_header_interruptible_deadline {

  private static final long MAGIC = 2L; // Preview
  private static final int PER_READ_WINDOW_MILLIS = 60_000;
  private static final int BUDGET_MILLIS = 300;
  private static final int CLIENT_PATIENCE_MILLIS = 5_000;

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

  private static RelayServer proxiedRelay() throws IOException {
    RelayServer relay =
        new RelayServer(
            0,
            MAGIC,
            emptyReader(),
            null,
            (base, peer) -> base,
            peer -> {},
            peer -> {},
            RelayServer.MAX_CONNECTIONS,
            true, // forwardedInbound: the reverse-SSH-forward shape, every peer is 127.0.0.1
            true); // expectProxyHeader
    relay.handshakeTimeoutMillis(PER_READ_WINDOW_MILLIS);
    relay.handshakeDeadlineMillis(BUDGET_MILLIS);
    return relay;
  }

  /**
   * Send {@code prefix} and then nothing; report whether the relay closed the connection before the
   * client's own patience ran out. A FIN ({@code read() == -1}) and an RST (a {@link
   * SocketException}) both mean the relay closed it.
   */
  private static boolean droppedAfterStallingOn(byte[] prefix) throws Exception {
    try (RelayServer relay = proxiedRelay()) {
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("127.0.0.1", relay.port()), 5_000);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(CLIENT_PATIENCE_MILLIS);
        OutputStream out = socket.getOutputStream();
        out.write(prefix);
        out.flush();
        try {
          return socket.getInputStream().read() < 0;
        } catch (SocketTimeoutException stillHeld) {
          return false;
        } catch (SocketException resetByTheRelaysClose) {
          return true;
        }
      }
    }
  }

  /** (−) A v1 line that stops before its CRLF is dropped at the budget, not the read window. */
  @Test
  @Timeout(60)
  void aV1HeaderStalledMidLineIsDroppedAtTheBudget() throws Exception {
    byte[] partial = "PROXY TCP4 203.0.113.7 10.0.".getBytes(StandardCharsets.US_ASCII);
    assertTrue(
        droppedAfterStallingOn(partial),
        "a sender stalled inside a PROXY v1 line must be dropped when the "
            + BUDGET_MILLIS
            + " ms budget expires, not held until the "
            + PER_READ_WINDOW_MILLIS
            + " ms per-read timeout");
  }

  /** (−) A v2 header that stops inside its address block is dropped at the budget. */
  @Test
  @Timeout(60)
  void aV2HeaderStalledMidAddressBlockIsDroppedAtTheBudget() throws Exception {
    byte[] partial = new byte[16 + 5]; // signature + meta declaring 12 bytes, then 5 of them
    System.arraycopy(ProxyProtocolHeader.V2_SIGNATURE, 0, partial, 0, 12);
    partial[12] = 0x21; // v2, PROXY
    partial[13] = 0x11; // AF_INET, STREAM
    partial[15] = 12; // len
    assertTrue(
        droppedAfterStallingOn(partial),
        "a sender stalled inside a PROXY v2 address block must be dropped at the budget");
  }

  /** (−) A sender stalled inside the 12-byte signature peek is dropped too. */
  @Test
  @Timeout(60)
  void aSenderStalledBeforeTheSignatureCompletesIsDroppedAtTheBudget() throws Exception {
    assertTrue(
        droppedAfterStallingOn("PROX".getBytes(StandardCharsets.US_ASCII)),
        "the peek read is part of the header step and shares its budget");
  }
}
