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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The composed light relay (the M58 light-relay): a single-upstream {@link RelayFollower} filling a
 * {@link WindowedChainReader}, and a public {@link RelayServer} fanning that window out to N peers
 * — plus an optional inbound-tx conduit ({@link RelayTxForwarder}) that the relay pushes up to its
 * upstream. <b>No ledger, no validation, no fork choice, no block production</b>: bean uploads each
 * block once to the relay, the relay serves it to all public peers from its datacenter uplink, and
 * public peers terminate at the relay (so the relay's listener logs <b>real source IPs</b>, unlike
 * the loopback splice of the socat/SSH forwarder it replaces).
 *
 * <p>Wiring is split out of {@link RelayMain} so it is testable without a process: construct it
 * against a fake upstream and a downstream peer, {@link #start()} it, and assert the peer syncs
 * from the relay.
 */
public final class RelayService implements AutoCloseable {

  /**
   * Resolved relay configuration.
   *
   * @param networkMagic the network magic (Preview 2 / Preprod 1 / Mainnet 764824073)
   * @param upstreamHost the single upstream (bean) host to follow — e.g. its WireGuard IP
   * @param upstreamPort the upstream port
   * @param listenPort the public fan-out listen port (0 ⇒ an ephemeral port, for tests)
   * @param windowHeaders header-window cap (≥ k + margin)
   * @param bodyCacheBlocks RAM body-cache cap when {@code bodyStore=mem} (default {@code
   *     windowHeaders} ⇒ a full-window cache, so no upstream refetch is needed)
   * @param txBuffer inbound-tx forward buffer size (0 ⇒ chain fan-out only, no tx forwarding)
   * @param reconnectBackoffMillis backoff before re-dialing the upstream after a drop
   * @param bodyStore {@code "mem"} (RAM, default — keeps the relay disk-free) or {@code "disk"}
   *     (off-heap bodies in segment files under {@code bodyDir}; for mainnet / constrained hosts)
   * @param bodyDir directory for the disk body store (used only when {@code bodyStore=disk})
   */
  public record Config(
      long networkMagic,
      String upstreamHost,
      int upstreamPort,
      int listenPort,
      int windowHeaders,
      int bodyCacheBlocks,
      int txBuffer,
      long reconnectBackoffMillis,
      String bodyStore,
      String bodyDir) {}

  private final Config config;
  private final WindowedChainReader window;
  private final RelayTxForwarder txForwarder; // nullable ⇒ chain fan-out only
  private final RelayServer relay;
  private final AtomicBoolean running = new AtomicBoolean(true);
  private volatile Thread follower;

  public RelayService(Config config) throws IOException {
    this.config = config;
    // Bodies live in RAM by default (disk-free relay); "disk" spills them to segment files under
    // bodyDir so a mainnet / memory-constrained relay keeps only the header ring + offset index
    // resident (the OS page cache keeps the hot tip fast).
    BodyStore bodyStore =
        "disk".equalsIgnoreCase(config.bodyStore())
            ? new DiskBodyStore(java.nio.file.Path.of(config.bodyDir()))
            : new InMemoryBodyStore(config.bodyCacheBlocks());
    this.window = new WindowedChainReader(config.windowHeaders(), bodyStore, null);
    this.txForwarder = config.txBuffer() > 0 ? new RelayTxForwarder(config.txBuffer()) : null;
    // The public fan-out listener. The per-peer reader is the identity (the `peer` label IS the
    // real
    // IP); the connect/disconnect callbacks log it — the observability the forwarder could not
    // give.
    this.relay =
        new RelayServer(
            config.listenPort(),
            config.networkMagic(),
            window,
            txForwarder,
            (base, peer) -> base,
            peer -> System.out.printf("📡 relay peer connected: %s%n", peer),
            peer -> System.out.printf("📴 relay peer disconnected: %s%n", peer));
  }

  /** Start following the upstream (on a virtual thread) and accepting public peers. */
  public void start() {
    follower =
        Thread.ofVirtual()
            .name("relay-follow")
            .start(
                () ->
                    RelayFollower.follow(
                        config.upstreamHost(),
                        config.upstreamPort(),
                        config.networkMagic(),
                        window,
                        running::get,
                        config.reconnectBackoffMillis(),
                        txForwarder));
    relay.start();
  }

  /** The bound public listen port (useful when constructed with port 0). */
  public int listenPort() {
    return relay.port();
  }

  /** The window the relay serves from (for observability/tests). */
  public WindowedChainReader window() {
    return window;
  }

  /** The inbound-tx conduit, when tx forwarding is enabled. */
  public Optional<RelayTxForwarder> txForwarder() {
    return Optional.ofNullable(txForwarder);
  }

  @Override
  public void close() {
    running.set(false); // stop the follow loop's reconnect
    Thread current = follower;
    if (current != null) {
      // Interrupt the follow thread so it does not stay parked on the upstream read until the next
      // upstream message / the socket read-timeout backstop (a virtual thread's blocking socket I/O
      // is interruptible). The follow loop then sees running=false and returns, closing its mux.
      current.interrupt();
    }
    relay.close(); // stop accepting + drop the public listener
    window.close(); // release any peer parked at the tip
    if (txForwarder != null) {
      txForwarder.close(); // release a provider parked awaiting a tx
    }
  }
}
