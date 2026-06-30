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
package com.zw3rk.bean.network.protocols.peerselection;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.peerselection.NonBlockingDnsResolver.Answer;
import com.zw3rk.bean.network.protocols.peerselection.NonBlockingDnsResolver.Status;
import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * TP-4 wire codec — exercised entirely offline. {@link NonBlockingDnsResolver#buildQuery} and
 * {@link NonBlockingDnsResolver#parseResponse} are the bug-prone surface (RFC 1035 §4: header,
 * question, name compression, CNAME, A/AAAA), so they are unit-tested byte-for-byte with hand-built
 * messages, positive and negative.
 */
final class NonBlockingDnsResolverWireTest {

  // ----------------------------------------------------------------------------------------------
  // Query building.
  // ----------------------------------------------------------------------------------------------

  @Test
  void buildQuery_headerAndQuestion_exactBytes() {
    byte[] q =
        NonBlockingDnsResolver.buildQuery(0x1234, "example.com", NonBlockingDnsResolver.TYPE_A);
    byte[] expected =
        hex(
            "1234" // id
                + "0100" // flags: RD=1
                + "0001" // qdcount
                + "0000" // ancount
                + "0000" // nscount
                + "0000" // arcount
                + "07"
                + "6578616d706c65" // "example"
                + "03"
                + "636f6d" // "com"
                + "00" // root label
                + "0001" // QTYPE = A
                + "0001"); // QCLASS = IN
    assertArrayEquals(expected, q);
  }

  @Test
  void buildQuery_aaaaQtypeAndTrailingDotAreNormalised() {
    byte[] withDot =
        NonBlockingDnsResolver.buildQuery(0x7F7F, "example.com.", NonBlockingDnsResolver.TYPE_AAAA);
    byte[] withoutDot =
        NonBlockingDnsResolver.buildQuery(0x7F7F, "example.com", NonBlockingDnsResolver.TYPE_AAAA);
    assertArrayEquals(withoutDot, withDot, "a trailing dot must encode identically");
    // QTYPE is the penultimate u16 — AAAA = 28 = 0x001C.
    assertEquals(0x00, withDot[withDot.length - 4] & 0xFF);
    assertEquals(0x1C, withDot[withDot.length - 3] & 0xFF);
  }

  @Test
  void buildQuery_rejectsOverlongLabel() {
    String tooLong = "a".repeat(64) + ".com"; // a DNS label may be at most 63 bytes
    assertThrows(
        IllegalArgumentException.class,
        () -> NonBlockingDnsResolver.buildQuery(1, tooLong, NonBlockingDnsResolver.TYPE_A));
  }

  // ----------------------------------------------------------------------------------------------
  // Response parsing — positive.
  // ----------------------------------------------------------------------------------------------

  @Test
  void parseResponse_followsCnameViaCompressionPointer_toARecord() {
    // www.example.com  ->  CNAME example.com  ->  A 93.184.216.34, with both RR owners and the
    // CNAME target expressed as compression pointers (RFC 1035 §4.1.4).
    ByteArrayOutputStream m = new ByteArrayOutputStream();
    header(m, 0x1234, /*qd*/ 1, /*an*/ 2);
    name(m, "www.example.com"); // question QNAME at offset 12; "example.com" begins at offset 16
    u16(m, NonBlockingDnsResolver.TYPE_A);
    u16(m, NonBlockingDnsResolver.CLASS_IN);
    // Answer 1: CNAME, owner = pointer to qname (offset 12), RDATA = pointer to "example.com" (16).
    pointer(m, 12);
    rrHead(m, NonBlockingDnsResolver.TYPE_CNAME, /*rdlength*/ 2);
    pointer(m, 16);
    // Answer 2: A, owner = pointer to "example.com" (offset 16), RDATA = 93.184.216.34.
    pointer(m, 16);
    rrHead(m, NonBlockingDnsResolver.TYPE_A, 4);
    m.writeBytes(new byte[] {(byte) 93, (byte) 184, (byte) 216, (byte) 34});

    Answer a = NonBlockingDnsResolver.parseResponse(m.toByteArray(), 0x1234);
    assertEquals(Status.OK, a.status());
    assertEquals(List.of(addr("93.184.216.34")), a.addresses());
  }

  @Test
  void parseResponse_collectsMultipleAAndAaaa() {
    ByteArrayOutputStream m = new ByteArrayOutputStream();
    header(m, 0xABCD, /*qd*/ 1, /*an*/ 4);
    name(m, "host.example");
    u16(m, NonBlockingDnsResolver.TYPE_A);
    u16(m, NonBlockingDnsResolver.CLASS_IN);
    // CNAME (skipped) then two A and one AAAA, all owned via a pointer to the question name.
    pointer(m, 12);
    rrHead(m, NonBlockingDnsResolver.TYPE_CNAME, 2);
    pointer(m, 12);
    pointer(m, 12);
    rrHead(m, NonBlockingDnsResolver.TYPE_A, 4);
    m.writeBytes(new byte[] {1, 2, 3, 4});
    pointer(m, 12);
    rrHead(m, NonBlockingDnsResolver.TYPE_A, 4);
    m.writeBytes(new byte[] {5, 6, 7, 8});
    pointer(m, 12);
    rrHead(m, NonBlockingDnsResolver.TYPE_AAAA, 16);
    m.writeBytes(
        new byte[] {
          0x20, 0x01, 0x0d, (byte) 0xb8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1
        }); // 2001:db8::1

    Answer a = NonBlockingDnsResolver.parseResponse(m.toByteArray(), 0xABCD);
    assertEquals(Status.OK, a.status());
    assertEquals(List.of(addr("1.2.3.4"), addr("5.6.7.8"), addr("2001:db8::1")), a.addresses());
  }

  @Test
  void parseResponse_noErrorWithNoRecordsIsOkEmpty() {
    ByteArrayOutputStream m = new ByteArrayOutputStream();
    header(m, 0x0042, /*qd*/ 1, /*an*/ 0);
    name(m, "empty.example");
    u16(m, NonBlockingDnsResolver.TYPE_A);
    u16(m, NonBlockingDnsResolver.CLASS_IN);

    Answer a = NonBlockingDnsResolver.parseResponse(m.toByteArray(), 0x0042);
    assertEquals(Status.OK, a.status());
    assertTrue(a.addresses().isEmpty(), "a valid response with no A/AAAA records is OK but empty");
  }

  // ----------------------------------------------------------------------------------------------
  // Response parsing — negative (every path must yield TRUNCATED/ERROR, never throw).
  // ----------------------------------------------------------------------------------------------

  @Test
  void parseResponse_truncatedBitSignalsFallback() {
    ByteArrayOutputStream m = new ByteArrayOutputStream();
    // flags = QR(0x8000) | TC(0x0200) | RD(0x0100) = 0x8300.
    u16(m, 0x4242); // id
    u16(m, 0x8300);
    u16(m, 0); // qd
    u16(m, 0); // an
    u16(m, 0); // ns
    u16(m, 0); // ar

    Answer a = NonBlockingDnsResolver.parseResponse(m.toByteArray(), 0x4242);
    assertEquals(Status.TRUNCATED, a.status(), "TC set must signal the caller to delegate");
  }

  @Test
  void parseResponse_shortMessageIsError() {
    Answer a = NonBlockingDnsResolver.parseResponse(new byte[] {0, 1, 2, 3, 4}, 0);
    assertEquals(Status.ERROR, a.status());
    assertTrue(a.addresses().isEmpty());
  }

  @Test
  void parseResponse_idMismatchIsError() {
    ByteArrayOutputStream m = new ByteArrayOutputStream();
    header(m, 0x1111, 0, 0);
    Answer a = NonBlockingDnsResolver.parseResponse(m.toByteArray(), 0x2222);
    assertEquals(Status.ERROR, a.status(), "an id that is not our query is rejected");
  }

  @Test
  void parseResponse_queryBitNotSetIsError() {
    ByteArrayOutputStream m = new ByteArrayOutputStream();
    u16(m, 0x3333); // id
    u16(m, 0x0100); // QR=0 (a request, not a response)
    u16(m, 0);
    u16(m, 0);
    u16(m, 0);
    u16(m, 0);
    Answer a = NonBlockingDnsResolver.parseResponse(m.toByteArray(), 0x3333);
    assertEquals(Status.ERROR, a.status());
  }

  @Test
  void parseResponse_rdlengthOverrunIsError() {
    ByteArrayOutputStream m = new ByteArrayOutputStream();
    header(m, 0x55, /*qd*/ 0, /*an*/ 1);
    m.write(0x00); // RR owner = root label
    u16(m, NonBlockingDnsResolver.TYPE_A);
    u16(m, NonBlockingDnsResolver.CLASS_IN);
    u16(m, 0); // ttl high
    u16(m, 0); // ttl low
    u16(m, 0x00FF); // RDLENGTH = 255, but no RDATA follows → must not throw, must be ERROR
    Answer a = NonBlockingDnsResolver.parseResponse(m.toByteArray(), 0x55);
    assertEquals(Status.ERROR, a.status());
  }

  @Test
  void parseResponse_unterminatedNameIsError() {
    ByteArrayOutputStream m = new ByteArrayOutputStream();
    header(m, 0x66, /*qd*/ 1, /*an*/ 0);
    m.write(0x07); // a label claiming 7 bytes, but the message ends here → name runs off the end
    Answer a = NonBlockingDnsResolver.parseResponse(m.toByteArray(), 0x66);
    assertEquals(Status.ERROR, a.status());
  }

  // ----------------------------------------------------------------------------------------------
  // skipName — compression pointer handling in isolation.
  // ----------------------------------------------------------------------------------------------

  @Test
  void skipName_pointerConsumesExactlyTwoBytes() {
    byte[] msg = hex("0000" + "C00C" + "FF"); // pointer at offset 2, trailing sentinel at 4
    assertEquals(4, NonBlockingDnsResolver.skipName(msg, 2));
  }

  @Test
  void skipName_labelsThenRootTerminator() {
    // "ab" (len 2) then root: 02 'a' 'b' 00  starting at offset 0.
    byte[] msg = new byte[] {2, 'a', 'b', 0};
    assertEquals(4, NonBlockingDnsResolver.skipName(msg, 0));
  }

  // ----------------------------------------------------------------------------------------------
  // Helpers.
  // ----------------------------------------------------------------------------------------------

  private static void header(ByteArrayOutputStream m, int id, int qd, int an) {
    u16(m, id);
    u16(m, 0x8180); // QR=1, RD=1, RA=1, RCODE=0
    u16(m, qd);
    u16(m, an);
    u16(m, 0); // ns
    u16(m, 0); // ar
  }

  /**
   * Append an RR's TYPE, CLASS(IN), TTL(256) and RDLENGTH (the owner name is written separately).
   */
  private static void rrHead(ByteArrayOutputStream m, int type, int rdlength) {
    u16(m, type);
    u16(m, NonBlockingDnsResolver.CLASS_IN);
    u16(m, 0); // ttl high
    u16(m, 256); // ttl low
    u16(m, rdlength);
  }

  private static void name(ByteArrayOutputStream m, String n) {
    for (String label : n.split("\\.")) {
      byte[] b = label.getBytes(StandardCharsets.US_ASCII);
      m.write(b.length);
      m.writeBytes(b);
    }
    m.write(0);
  }

  private static void pointer(ByteArrayOutputStream m, int offset) {
    m.write(0xC0 | ((offset >>> 8) & 0x3F));
    m.write(offset & 0xFF);
  }

  private static void u16(ByteArrayOutputStream m, int v) {
    m.write((v >>> 8) & 0xFF);
    m.write(v & 0xFF);
  }

  private static InetAddress addr(String s) {
    try {
      return InetAddress.getByName(s);
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private static byte[] hex(String s) {
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(i * 2, i * 2 + 2), 16);
    }
    return out;
  }
}
