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

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;

/**
 * Test helper: a listening socket for a peer the test then dials over loopback.
 *
 * <p>{@code new ServerSocket(0)} binds the wildcard address. On macOS such a bind succeeds on an
 * ephemeral port that another local process already holds on {@code 127.0.0.1} (Lima, Tailscale,
 * editors), and a dial to {@code localhost:<port>} then reaches that other process, not the test's
 * socket. A bind on the loopback address is refused by the kernel for such a port, so the kernel
 * picks another one. The test must also dial the same address, not the name {@code localhost}.
 */
final class LoopbackBind {
  private LoopbackBind() {}

  /** The loopback address both the listener binds and the client dials. */
  static InetAddress address() {
    return InetAddress.getLoopbackAddress();
  }

  /** The textual form of {@link #address()}, for APIs that take a host string. */
  static String host() {
    return address().getHostAddress();
  }

  /** A listening socket on an ephemeral port of the loopback address only. */
  static ServerSocket serverSocket() throws IOException {
    return new ServerSocket(0, 50, address());
  }
}
