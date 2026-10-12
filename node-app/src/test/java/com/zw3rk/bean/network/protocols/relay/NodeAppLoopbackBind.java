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

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Test helper: a listening socket (or a {@link RelayServer} on one) for a peer the test then dials
 * over loopback.
 *
 * <p>{@code new ServerSocket(0)} and {@code new RelayServer(0, ...)} bind the wildcard address. On
 * macOS such a bind succeeds on an ephemeral port that another local process already holds on
 * {@code 127.0.0.1} (Lima, Tailscale, editors), and a dial to {@code localhost:<port>} then reaches
 * that other process, not the test's socket. A bind on the loopback address is refused by the
 * kernel for such a port, so the kernel picks another one. The test must also dial the same
 * address, not the name {@code localhost}.
 *
 * <p>This class lives in the {@code relay} package (a split package on the test class path, as the
 * module has no {@code module-info}) so it can use the package-private {@link RelayServer}
 * constructor that takes a bound {@link ServerSocket}; no production code changes. It mirrors the
 * helper of the same purpose in network-protocols' test sources, which node-app cannot see.
 */
public final class NodeAppLoopbackBind {
  private NodeAppLoopbackBind() {}

  /** The loopback address both the listener binds and the client dials. */
  public static InetAddress address() {
    return InetAddress.getLoopbackAddress();
  }

  /** The textual form of {@link #address()}, for APIs that take a host string. */
  public static String host() {
    return address().getHostAddress();
  }

  /** The address to dial for a listener on {@code port}. */
  public static InetSocketAddress address(int port) {
    return new InetSocketAddress(address(), port);
  }

  /** A listening socket on an ephemeral port of the loopback address only. */
  public static ServerSocket serverSocket() throws IOException {
    return new ServerSocket(0, 50, address());
  }

  /** As {@code new RelayServer(0, magic, reader)}, but bound to loopback. */
  public static RelayServer relay(long magic, ChainReader reader) throws IOException {
    return relay(magic, reader, null);
  }

  /** As {@code new RelayServer(0, magic, reader, txConsumer)}, but bound to loopback. */
  public static RelayServer relay(long magic, ChainReader reader, TxConsumer txConsumer)
      throws IOException {
    return relay(magic, reader, txConsumer, (base, peer) -> base, p -> {}, p -> {});
  }

  /** As the 7-argument {@code RelayServer} constructor, but bound to loopback. */
  public static RelayServer relay(
      long magic,
      ChainReader reader,
      TxConsumer txConsumer,
      BiFunction<ChainReader, String, ChainReader> perPeerReader,
      Consumer<String> onPeerConnected,
      Consumer<String> onPeerDisconnected)
      throws IOException {
    return relay(
        magic,
        reader,
        txConsumer,
        perPeerReader,
        onPeerConnected,
        onPeerDisconnected,
        RelayServer.MAX_CONNECTIONS,
        false,
        false);
  }

  /** As the 8-argument {@code RelayServer} constructor (cap, forwarded), but bound to loopback. */
  public static RelayServer relay(
      long magic,
      ChainReader reader,
      TxConsumer txConsumer,
      BiFunction<ChainReader, String, ChainReader> perPeerReader,
      Consumer<String> onPeerConnected,
      Consumer<String> onPeerDisconnected,
      int maxConnections,
      boolean forwardedInbound)
      throws IOException {
    return relay(
        magic,
        reader,
        txConsumer,
        perPeerReader,
        onPeerConnected,
        onPeerDisconnected,
        maxConnections,
        forwardedInbound,
        false);
  }

  /** As the canonical public {@code RelayServer} constructor, but bound to loopback. */
  public static RelayServer relay(
      long magic,
      ChainReader reader,
      TxConsumer txConsumer,
      BiFunction<ChainReader, String, ChainReader> perPeerReader,
      Consumer<String> onPeerConnected,
      Consumer<String> onPeerDisconnected,
      int maxConnections,
      boolean forwardedInbound,
      boolean expectProxyHeader)
      throws IOException {
    return new RelayServer(
        serverSocket(),
        magic,
        reader,
        txConsumer,
        perPeerReader,
        onPeerConnected,
        onPeerDisconnected,
        maxConnections,
        forwardedInbound,
        expectProxyHeader);
  }
}
