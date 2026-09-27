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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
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
 * BEAN-AR2-20260818-16 — <b>the PROXY protocol header is parsed before the handshake deadline is
 * armed, and its v2 length field was uncapped.</b>
 *
 * <p>{@code RelayServer.serve} reads the PROXY header first (so the peer label can carry the real
 * client IP) and only afterwards arms the BEAN-AR-20260818-03 total handshake deadline. In that
 * window the only bound was the per-read {@code SO_TIMEOUT}, which any read returning ≥ 1 byte
 * restarts. The v2 parser then allocated and read a {@code u16}-declared address block with no cap:
 * {@code len = 65535} dribbled one byte per read window holds a global — and, on an {@code
 * expectProxyHeader} listener, per-IP-exempt — connection slot for roughly 7.5 days.
 *
 * <p>The two fixes are independent and both are pinned here: a declared length larger than a header
 * we would ever accept is refused <em>before</em> the read, and the whole parse runs inside the same
 * total budget as the handshake that follows it.
 *
 * <p><b>What the peer owes.</b> A PROXY header is the balancer's own preamble, written in full
 * before it forwards a single client byte; there is no state in which a conforming sender pauses
 * inside it. The honest cases below therefore include a header delivered slowly and in pieces, which
 * must still parse.
 */
final class Regression_ar2_16_proxy_header_deadline {

  private static final long MS = 1_000_000L;
  private static final long MAGIC = 2L; // Preview

  /** v2 meta: ver=2 cmd=PROXY, AF_INET+STREAM, and a declared address-block length. */
  private static byte[] v2Header(int len) {
    byte[] header = new byte[16];
    System.arraycopy(ProxyProtocolHeader.V2_SIGNATURE, 0, header, 0, 12);
    header[12] = 0x21;
    header[13] = 0x11;
    header[14] = (byte) (len >> 8);
    header[15] = (byte) len;
    return header;
  }

  private static PushbackInputStream push(byte[] bytes) {
    return new PushbackInputStream(
        new ByteArrayInputStream(bytes), ProxyProtocolHeader.PEEK_BYTES);
  }

  // -- the declared-length cap ------------------------------------------------------------------

  @Test
  void aV2HeaderDeclaringAnImpossibleAddressBlockIsRefusedBeforeItIsRead() throws Exception {
    // 65535 is the largest a u16 can say and ~1800x the largest address block that exists
    // (AF_INET6 = 36). Reading it is what buys the attacker days of slot time.
    ProxyProtocolException rejected =
        assertThrows(
            ProxyProtocolException.class, () -> ProxyProtocolHeader.parse(push(v2Header(65535))));
    assertTrue(
        rejected.getMessage().contains("65535") && rejected.getMessage().contains("cap"),
        "the declared length must be refused on its face, not discovered by reading it: "
            + rejected.getMessage());
  }

  @Test
  void aBalancerThatAppendsTlvsIsStillAccepted() throws Exception {
    // The cap must not be the bare family size: the spec's `len` covers the address block PLUS any
    // TLV vector, and real balancers append them (AWS NLB's VPC-endpoint TLV, HAProxy's CRC32C /
    // UNIQUE_ID). Rejecting at 36 would refuse conforming senders — a reject-valid, which is the
    // more expensive failure of the two.
    byte[] addressAndTlv = new byte[12 + 9];
    addressAndTlv[0] = (byte) 203; // src 203.0.113.7
    addressAndTlv[1] = 0;
    addressAndTlv[2] = 113;
    addressAndTlv[3] = 7;
    addressAndTlv[4] = 10; // dst 10.0.0.1
    addressAndTlv[7] = 1;
    addressAndTlv[8] = (byte) 0xC7; // sport 51000
    addressAndTlv[9] = 0x38;
    addressAndTlv[10] = 0x0B; // dport 3001
    addressAndTlv[11] = (byte) 0xB9;
    addressAndTlv[12] = (byte) 0xEA; // a PP2 TLV: type, u16 length, 6 payload bytes
    addressAndTlv[13] = 0x00;
    addressAndTlv[14] = 0x06;

    byte[] wire = new byte[16 + addressAndTlv.length];
    System.arraycopy(v2Header(addressAndTlv.length), 0, wire, 0, 16);
    System.arraycopy(addressAndTlv, 0, wire, 16, addressAndTlv.length);

    ProxyProtocolHeader.Proxied proxied =
        assertInstanceOf(
            ProxyProtocolHeader.Proxied.class,
            ProxyProtocolHeader.parse(push(wire)),
            "a TLV-bearing v2 header is a conforming header");
    assertEquals("203.0.113.7", proxied.source().getHostAddress());
    assertEquals(51000, proxied.sourcePort());
  }

  // -- the total deadline -----------------------------------------------------------------------

  /** A stream that hands over exactly one byte per read, after a pause — a socket-shaped dribble. */
  private static final class Dribble extends InputStream {
    private final byte[] bytes;
    private final long pauseMillis;
    private int pos;

    Dribble(byte[] bytes, long pauseMillis) {
      this.bytes = bytes;
      this.pauseMillis = pauseMillis;
    }

    @Override
    public int read() throws IOException {
      try {
        Thread.sleep(pauseMillis);
      } catch (InterruptedException interrupted) {
        Thread.currentThread().interrupt();
        throw new IOException(interrupted);
      }
      return pos < bytes.length ? bytes[pos++] & 0xFF : -1;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (len == 0) {
        return 0;
      }
      int one = read(); // exactly one byte per call, as a socket read returns what has arrived
      if (one < 0) {
        return -1;
      }
      b[off] = (byte) one;
      return 1;
    }
  }

  @Test
  @Timeout(60)
  void aDribbledAddressBlockIsEndedByTheTotalBudgetNotByThePerReadTimeout() throws Exception {
    // Every byte arrives promptly (5 ms), so no per-read timeout can ever fire. 512 bytes at that
    // rate is ~2.6 s of stream — 17x the budget below — and only a total deadline can end it.
    byte[] wire = new byte[16 + 512];
    System.arraycopy(v2Header(512), 0, wire, 0, 16);

    PushbackInputStream in =
        new PushbackInputStream(new Dribble(wire, 5), ProxyProtocolHeader.PEEK_BYTES);
    ProxyProtocolException expired =
        assertThrows(
            ProxyProtocolException.class, () -> ProxyProtocolHeader.parse(in, 150 * MS));
    assertTrue(
        expired.getMessage().contains("deadline"),
        "the parse must end on its own budget: " + expired.getMessage());
  }

  @Test
  @Timeout(60)
  void anHonestHeaderDeliveredSlowlyAndInPiecesStillParses() throws Exception {
    // The guard on the deadline. A balancer that is merely slow — every byte one read apart — must
    // NOT be refused: dropping a conforming sender costs every peer behind that balancer.
    byte[] line =
        "PROXY TCP4 203.0.113.7 10.0.0.1 51000 3001\r\n".getBytes(StandardCharsets.US_ASCII);
    PushbackInputStream in =
        new PushbackInputStream(new Dribble(line, 5), ProxyProtocolHeader.PEEK_BYTES);

    ProxyProtocolHeader.Proxied proxied =
        assertInstanceOf(
            ProxyProtocolHeader.Proxied.class,
            ProxyProtocolHeader.parse(in, 30_000 * MS),
            "a slow but conforming header must still be read");
    assertEquals("203.0.113.7", proxied.source().getHostAddress());
  }

  @Test
  void anUnproxiedConnectionIsStillDetectedWithTheDeadlineArmed() throws Exception {
    // The mixed-listener fallback (a private-network sibling / loopback tunnel peer sends no header)
    // must survive the new argument: the peeked bytes are pushed back and the mux sees them.
    byte[] muxBytes = {0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0A, 0x0B};
    PushbackInputStream in = push(muxBytes);
    assertInstanceOf(
        ProxyProtocolHeader.Absent.class, ProxyProtocolHeader.parse(in, 30_000 * MS));
    assertEquals(0x00, in.read(), "the peeked prefix is intact for the mux");
  }

  // -- the relay leg: the parse shares the handshake budget --------------------------------------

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

  @Test
  @Timeout(120)
  void aRelayDropsAPeerThatDribblesAProxyHeaderPastTheConnectionBudget() throws Exception {
    try (RelayServer relay =
        new RelayServer(
            0,
            MAGIC,
            emptyReader(),
            null,
            (base, peer) -> base,
            peer -> {},
            peer -> {},
            RelayServer.MAX_CONNECTIONS,
            true, // forwardedInbound: the per-IP cap is waived, so one source can hold the surface
            true)) { // expectProxyHeader
      relay.handshakeTimeoutMillis(10_000); // the per-read window: generous, and never tripped
      relay.handshakeDeadlineMillis(400); // the total budget under test
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", relay.port()), 5_000);
        socket.setTcpNoDelay(true);
        socket.setSoTimeout(15_000);
        OutputStream out = socket.getOutputStream();
        out.write(v2Header(512)); // a legal declared length, under the cap
        out.flush();

        Thread dribbler =
            Thread.ofVirtual()
                .start(
                    () -> {
                      try {
                        for (int i = 0; i < 512; i++) {
                          out.write(0);
                          out.flush();
                          Thread.sleep(50); // 25.6 s of stream, all inside the per-read window
                        }
                      } catch (IOException | InterruptedException dropped) {
                        // the relay closed us — which is the point
                      }
                    });
        try {
          // Dropped is EITHER end of the relay's close: a FIN (read() == -1) or an RST (a
          // SocketException — "Connection reset"). The RST arrives when the dribbler's next byte
          // lands on the closed socket before this thread reads the FIN, or when the relay closes
          // with dribbled bytes still unread; under host load that ordering is common, and it is
          // still proof of the drop. Only the client's own read timeout means the slot is held.
          boolean dropped;
          try {
            dropped = socket.getInputStream().read() < 0;
          } catch (SocketTimeoutException stillHeld) {
            dropped = false;
          } catch (SocketException resetByTheRelaysClose) {
            dropped = true;
          }
          assertTrue(
              dropped,
              "a peer dribbling a PROXY header must be dropped by the connection budget; the"
                  + " per-read SO_TIMEOUT never fires and the pre-auth slot is held for days");
        } finally {
          dribbler.interrupt();
          dribbler.join(5_000);
        }
      }
    }
  }
}
