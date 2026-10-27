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

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.ByteArrayInputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * T111 (S7-R7-C1): {@code parseIpv6} must reject {@code .}-leading strings before they reach {@link
 * java.net.InetAddress#getByName}. OpenJDK only takes its local IPv6-literal path when the first
 * character is a hex digit or {@code ':'}; a {@code .}-leading string such as {@code .::1} passes
 * the character gate yet falls through to a blocking native {@code getaddrinfo} DNS lookup on the
 * accept thread.
 */
final class Regression_t111_proxy_ipv6_rejects_dot_leading_literal {

  private static ProxyProtocolHeader parseLine(String line) throws Exception {
    byte[] bytes = line.getBytes(StandardCharsets.US_ASCII);
    try (PushbackInputStream in = new PushbackInputStream(new ByteArrayInputStream(bytes), 16)) {
      return ProxyProtocolHeader.parse(in);
    }
  }

  @Test
  void dotLeadingIpv6IsRejectedWithoutDns() throws Exception {
    // Would previously reach InetAddress.getByName(".::1") and its native DNS lookup.
    assertThrows(
        ProxyProtocolException.class, () -> parseLine("PROXY TCP6 .::1 ::1 1234 5678\r\n"));
  }

  @Test
  void canonicalIpv6LiteralsStillParse() throws Exception {
    assertInstanceOf(
        ProxyProtocolHeader.Proxied.class, parseLine("PROXY TCP6 ::1 ::1 1234 5678\r\n"));
    assertInstanceOf(
        ProxyProtocolHeader.Proxied.class,
        parseLine("PROXY TCP6 2001:db8::1 2001:db8::2 1234 5678\r\n"));
  }
}
