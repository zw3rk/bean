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
package com.zw3rk.bean.node.n2n;

import java.util.Objects;

/** An immutable, owner-neutral N2N dial endpoint. */
public record PeerEndpoint(String host, int port) {

  public PeerEndpoint {
    Objects.requireNonNull(host, "host");
    host = host.trim();
    if (host.isEmpty()) {
      throw new IllegalArgumentException("host must not be blank");
    }
    if (host.indexOf('\0') >= 0) {
      throw new IllegalArgumentException("host must not contain NUL");
    }
    if (port < 1 || port > 65_535) {
      throw new IllegalArgumentException("port outside [1, 65535]: " + port);
    }
  }

  /**
   * Parse {@code host:port} or bracketed {@code [IPv6]:port}. Bare IPv6 authorities are rejected
   * because their port boundary is ambiguous.
   */
  public static PeerEndpoint parse(String authority) {
    Objects.requireNonNull(authority, "authority");
    String value = authority.trim();
    if (value.startsWith("[")) {
      int close = value.indexOf(']');
      if (close <= 1 || close + 1 >= value.length() || value.charAt(close + 1) != ':') {
        throw new IllegalArgumentException("malformed bracketed peer endpoint: " + authority);
      }
      return new PeerEndpoint(
          value.substring(1, close), parsePort(value.substring(close + 2), authority));
    }
    int colon = value.lastIndexOf(':');
    if (colon <= 0 || colon != value.indexOf(':') || colon + 1 == value.length()) {
      throw new IllegalArgumentException("peer endpoint must be host:port: " + authority);
    }
    return new PeerEndpoint(
        value.substring(0, colon), parsePort(value.substring(colon + 1), authority));
  }

  private static int parsePort(String value, String authority) {
    try {
      return Integer.parseInt(value);
    } catch (NumberFormatException invalid) {
      throw new IllegalArgumentException("invalid peer endpoint port: " + authority, invalid);
    }
  }

  @Override
  public String toString() {
    return host.indexOf(':') >= 0 ? "[" + host + "]:" + port : host + ":" + port;
  }
}
