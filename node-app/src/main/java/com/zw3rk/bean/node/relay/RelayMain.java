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

import java.util.concurrent.CountDownLatch;

/**
 * Entry point for the light fan-out relay ({@code bean --relay-mode}, or {@code make relay}):
 * follow ONE upstream (a NAT'd bean producer, reached over its WireGuard/loopback link) and fan its
 * chain out to public peers from this datacenter host — <b>no ledger, no validation, no block
 * production</b>, so it needs <b>no native crypto</b> (which keeps the Linux packaging trivial). It
 * is bean's datacenter amplifier, the proper successor to the per-port socat/SSH forwarder: bean
 * uploads each block once, the relay serves N peers from a fast uplink, and the relay logs real
 * peer IPs.
 *
 * <p>See {@code lode/research/networking/light-relay-design.md} (design) and {@code
 * lode/plan/light-relay-build-handoff.md} (deploy).
 */
public final class RelayMain {

  private RelayMain() {}

  /** Window margin above k, so a briefly-lagged peer still finds an intersection (design §2.2). */
  private static final int WINDOW_MARGIN = 600;

  public static void main(String[] args) throws Exception {
    run(args);
  }

  /**
   * Parse args, build the {@link RelayService}, run until SIGTERM. Package-visible for delegation.
   */
  public static void run(String[] args) throws Exception {
    RelayService.Config config = parseConfig(args);
    RelayService service = new RelayService(config);

    CountDownLatch shutdown = new CountDownLatch(1);
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  service.close();
                  shutdown.countDown();
                },
                "relay-shutdown"));

    service.start();
    System.out.printf(
        "🛰  bean light relay: following magic %d at %s:%d; fanning out on :%d%n",
        config.networkMagic(), config.upstreamHost(), config.upstreamPort(), service.listenPort());
    System.out.printf(
        "    window %d headers, body cache %d blocks, tx-buffer %d%n",
        config.windowHeaders(), config.bodyCacheBlocks(), config.txBuffer());
    shutdown.await();
  }

  /**
   * Parse the relay CLI args into a resolved {@link RelayService.Config}: {@code --network} derives
   * the magic + k (window default = k + margin), {@code --upstream host:port} is required, and the
   * body cache defaults to the full window (no upstream refetch). Package-visible +
   * side-effect-free so it is unit-testable.
   */
  static RelayService.Config parseConfig(String[] args) {
    String network = "preview";
    String upstream = null; // required: host:port of the bean producer to follow
    int listenPort = 3001;
    Integer windowHeaders = null; // default: k + margin
    Integer bodyCacheBlocks = null; // default: == windowHeaders (full-window cache, no refetch)
    int txBuffer = 1024; // 0 ⇒ chain fan-out only
    long reconnectBackoffMillis = 5_000;

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--network" -> network = args[++i];
        case "--upstream" -> upstream = args[++i];
        case "--listen" -> listenPort = Integer.parseInt(args[++i]);
        case "--window-headers" -> windowHeaders = Integer.parseInt(args[++i]);
        case "--body-cache-blocks" -> bodyCacheBlocks = Integer.parseInt(args[++i]);
        case "--tx-buffer" -> txBuffer = Integer.parseInt(args[++i]);
        case "--reconnect-backoff-ms" -> reconnectBackoffMillis = Long.parseLong(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (upstream == null) {
      throw new IllegalArgumentException(
          "--upstream <host:port> is required (the bean producer this relay fans out)");
    }

    long magic = magicFor(network);
    int k = securityParam(magic);
    int window = windowHeaders != null ? windowHeaders : k + WINDOW_MARGIN;
    int bodyCache = bodyCacheBlocks != null ? bodyCacheBlocks : window;
    int colon = upstream.lastIndexOf(':');
    String host = colon > 0 ? upstream.substring(0, colon) : upstream;
    int port = colon > 0 ? Integer.parseInt(upstream.substring(colon + 1)) : 3001;

    return new RelayService.Config(
        magic, host, port, listenPort, window, bodyCache, txBuffer, reconnectBackoffMillis);
  }

  /** Network magic from a network name (no crypto/genesis needed — the relay validates nothing). */
  static long magicFor(String network) {
    return switch (network) {
      case "preview" -> 2L;
      case "preprod" -> 1L;
      case "mainnet" -> 764824073L;
      default -> throw new IllegalArgumentException("unknown network: " + network);
    };
  }

  /** The security parameter k (the max rollback depth): Preview 432, preprod/mainnet 2160. */
  static int securityParam(long magic) {
    return magic == 2L ? 432 : 2160;
  }
}
