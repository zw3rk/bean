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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link ProxyProtocolHeader} — the accept-side PROXY protocol reader that recovers
 * a proxied peer's real client IP on the {@code bean-relays} fan-out (#89/#96). It must:
 *
 * <ul>
 *   <li><b>+</b> parse a valid v1 ({@code TCP4}/{@code TCP6}) and v2 (binary) header and surface
 *       the real source endpoint;
 *   <li><b>+</b> consume <em>exactly</em> the header bytes, leaving the following mux bytes intact;
 *   <li><b>−</b> reject a malformed/truncated header (present signature, broken body);
 *   <li><b>edge</b> treat {@code UNKNOWN}/{@code LOCAL} as a valid addressless header, and a stream
 *       with no PROXY signature as {@link ProxyProtocolHeader.Absent} (pushing the peeked bytes
 *       back) so the un-proxied swarm-sibling / loopback path is unaffected.
 * </ul>
 */
final class ProxyProtocolHeaderTest {

  private static PushbackInputStream stream(byte[] bytes) {
    return new PushbackInputStream(new ByteArrayInputStream(bytes), 16);
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  // ---- v1 (human-readable) --------------------------------------------------------------------

  @Test
  void parsesValidV1Tcp4AndRecoversTheClientEndpoint() throws Exception {
    byte[] line =
        "PROXY TCP4 203.0.113.7 10.0.0.1 51000 3001\r\n".getBytes(StandardCharsets.US_ASCII);
    ProxyProtocolHeader h = ProxyProtocolHeader.parse(stream(line));

    ProxyProtocolHeader.Proxied p =
        assertInstanceOf(ProxyProtocolHeader.Proxied.class, h, "a valid v1 header is Proxied");
    assertEquals("203.0.113.7", p.source().getHostAddress(), "the REAL client IP, not the proxy");
    assertEquals(51000, p.sourcePort());
    assertEquals("10.0.0.1", p.dest().getHostAddress());
    assertEquals(3001, p.destPort());
  }

  @Test
  void parsesValidV1Tcp6() throws Exception {
    byte[] line =
        "PROXY TCP6 2606:4700:4700::1111 fdaa:0:1::2 40000 3001\r\n"
            .getBytes(StandardCharsets.US_ASCII);
    ProxyProtocolHeader.Proxied p =
        assertInstanceOf(
            ProxyProtocolHeader.Proxied.class, ProxyProtocolHeader.parse(stream(line)));
    assertEquals("2606:4700:4700:0:0:0:0:1111", p.source().getHostAddress());
    assertEquals(40000, p.sourcePort());
  }

  @Test
  void v1LeavesTheFollowingMuxBytesIntact() throws Exception {
    byte[] line = "PROXY TCP4 1.2.3.4 5.6.7.8 9 10\r\n".getBytes(StandardCharsets.US_ASCII);
    byte[] mux = {0x00, 0x11, 0x22, 0x33, (byte) 0xAA, (byte) 0xBB};
    PushbackInputStream in = stream(concat(line, mux));

    assertInstanceOf(ProxyProtocolHeader.Proxied.class, ProxyProtocolHeader.parse(in));

    // Exactly the header was consumed; the mux frame bytes remain, byte-for-byte.
    ByteArrayOutputStream rest = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      rest.write(b);
    }
    assertArrayEquals(mux, rest.toByteArray(), "the parser must not over-read into the mux frames");
  }

  @Test
  void v1UnknownIsAValidAddresslessLocalHeader() throws Exception {
    byte[] line = "PROXY UNKNOWN\r\n".getBytes(StandardCharsets.US_ASCII);
    assertInstanceOf(ProxyProtocolHeader.Local.class, ProxyProtocolHeader.parse(stream(line)));
  }

  // ---- v1 negative ----------------------------------------------------------------------------

  @Test
  void v1TruncatedWithoutCrlfIsRejected() {
    byte[] line = "PROXY TCP4 1.2.3.4 5.6.7.8 9 10".getBytes(StandardCharsets.US_ASCII); // no CRLF
    assertThrows(
        ProxyProtocolException.class,
        () -> ProxyProtocolHeader.parse(stream(line)),
        "a PROXY signature with no CRLF terminator is malformed");
  }

  @Test
  void v1WithABadOctetIsRejected() {
    byte[] line = "PROXY TCP4 1.2.3.999 5.6.7.8 9 10\r\n".getBytes(StandardCharsets.US_ASCII);
    assertThrows(ProxyProtocolException.class, () -> ProxyProtocolHeader.parse(stream(line)));
  }

  @Test
  void v1WithAnOutOfRangePortIsRejected() {
    byte[] line = "PROXY TCP4 1.2.3.4 5.6.7.8 70000 10\r\n".getBytes(StandardCharsets.US_ASCII);
    assertThrows(ProxyProtocolException.class, () -> ProxyProtocolHeader.parse(stream(line)));
  }

  @Test
  void v1WithTooFewFieldsIsRejected() {
    byte[] line = "PROXY TCP4 1.2.3.4 5.6.7.8 9\r\n".getBytes(StandardCharsets.US_ASCII);
    assertThrows(ProxyProtocolException.class, () -> ProxyProtocolHeader.parse(stream(line)));
  }

  // ---- v2 (binary) ----------------------------------------------------------------------------

  private static byte[] v2Ipv4(byte[] src, byte[] dst, int sport, int dport, int cmd, int family) {
    byte[] addr = new byte[12];
    System.arraycopy(src, 0, addr, 0, 4);
    System.arraycopy(dst, 0, addr, 4, 4);
    addr[8] = (byte) (sport >> 8);
    addr[9] = (byte) sport;
    addr[10] = (byte) (dport >> 8);
    addr[11] = (byte) dport;
    byte[] meta = {
      (byte) (0x20 | cmd),
      (byte) ((family << 4) | 0x1),
      (byte) (addr.length >> 8),
      (byte) addr.length
    };
    return concat(concat(ProxyProtocolHeader.V2_SIGNATURE, meta), addr);
  }

  @Test
  void parsesValidV2Ipv4() throws Exception {
    byte[] header =
        v2Ipv4(
            new byte[] {(byte) 198, 51, 100, 23},
            new byte[] {10, 0, 0, 1},
            52000,
            3001,
            0x1 /* PROXY */,
            0x1 /* AF_INET */);
    ProxyProtocolHeader.Proxied p =
        assertInstanceOf(
            ProxyProtocolHeader.Proxied.class, ProxyProtocolHeader.parse(stream(header)));
    assertEquals("198.51.100.23", p.source().getHostAddress());
    assertEquals(52000, p.sourcePort());
    assertEquals(3001, p.destPort());
  }

  @Test
  void v2LeavesTheFollowingMuxBytesIntact() throws Exception {
    byte[] header = v2Ipv4(new byte[] {1, 2, 3, 4}, new byte[] {5, 6, 7, 8}, 1, 2, 0x1, 0x1);
    byte[] mux = {(byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF};
    PushbackInputStream in = stream(concat(header, mux));

    assertInstanceOf(ProxyProtocolHeader.Proxied.class, ProxyProtocolHeader.parse(in));
    ByteArrayOutputStream rest = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      rest.write(b);
    }
    assertArrayEquals(mux, rest.toByteArray());
  }

  @Test
  void v2LocalCommandIsAddressless() throws Exception {
    // A v2 LOCAL header (command nibble 0) with an empty address block — a balancer health check.
    byte[] meta = {0x20, 0x00, 0x00, 0x00}; // ver=2, cmd=LOCAL, AF_UNSPEC, len=0
    byte[] header = concat(ProxyProtocolHeader.V2_SIGNATURE, meta);
    assertInstanceOf(ProxyProtocolHeader.Local.class, ProxyProtocolHeader.parse(stream(header)));
  }

  @Test
  void v2TruncatedAddressBlockIsRejected() {
    // Declares a 12-byte AF_INET block but supplies only 4 bytes → truncated.
    byte[] meta = {0x21, 0x11, 0x00, 0x0C}; // ver=2 cmd=PROXY, AF_INET+STREAM, len=12
    byte[] partial = {1, 2, 3, 4};
    byte[] header = concat(concat(ProxyProtocolHeader.V2_SIGNATURE, meta), partial);
    assertThrows(ProxyProtocolException.class, () -> ProxyProtocolHeader.parse(stream(header)));
  }

  @Test
  void v2WrongVersionNibbleIsRejected() {
    byte[] meta = {0x31, 0x11, 0x00, 0x0C}; // version nibble 3 (not 2)
    byte[] header = concat(ProxyProtocolHeader.V2_SIGNATURE, meta);
    assertThrows(ProxyProtocolException.class, () -> ProxyProtocolHeader.parse(stream(header)));
  }

  // ---- absent (un-proxied): no signature ⇒ push back + fall back ------------------------------

  @Test
  void aStreamWithoutAPROXYSignatureIsAbsentAndBytesArePushedBack() throws Exception {
    // A raw mux frame (no PROXY prefix) — a direct private-network sibling / loopback tunnel peer.
    byte[] mux = {0x00, 0x0F, 0x42, 0x40, 0x00, 0x00, 0x00, 0x2A, 0x11, 0x22, 0x33, 0x44, 0x55};
    PushbackInputStream in = stream(mux);

    assertInstanceOf(ProxyProtocolHeader.Absent.class, ProxyProtocolHeader.parse(in));

    // The full prefix was pushed back — the mux handshake sees the stream untouched.
    ByteArrayOutputStream rest = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      rest.write(b);
    }
    assertArrayEquals(mux, rest.toByteArray(), "an absent header must not consume any bytes");
  }

  @Test
  void aVeryShortStreamIsAbsentNotAnError() throws Exception {
    byte[] few = {0x01, 0x02, 0x03};
    PushbackInputStream in = stream(few);
    assertInstanceOf(ProxyProtocolHeader.Absent.class, ProxyProtocolHeader.parse(in));
    ByteArrayOutputStream rest = new ByteArrayOutputStream();
    int b;
    while ((b = in.read()) >= 0) {
      rest.write(b);
    }
    assertArrayEquals(few, rest.toByteArray());
  }
}
