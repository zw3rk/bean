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

import com.zw3rk.bean.node.NetworkTarget;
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
    if (config.upstreamListenPort() > 0) {
      System.out.printf(
          "🛰  bean light relay: magic %d; awaiting the producer's dial-in on :%d; fanning out on"
              + " :%d%n",
          config.networkMagic(), service.upstreamListenPort(), service.listenPort());
    } else {
      System.out.printf(
          "🛰  bean light relay: following magic %d at %s:%d; fanning out on :%d%n",
          config.networkMagic(),
          config.upstreamHost(),
          config.upstreamPort(),
          service.listenPort());
    }
    System.out.printf(
        "    window %d headers, bodies=%s%s, tx-buffer %d%n",
        config.windowHeaders(),
        config.bodyStore(),
        "disk".equals(config.bodyStore())
            ? " (" + config.bodyDir() + ")"
            : " (cache " + config.bodyCacheBlocks() + ")",
        config.txBuffer());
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
    String upstream = null; // dial mode (topology ii): host:port of the bean producer to follow
    Integer upstreamListen = null; // listen mode (topology i): port the producer dials in on
    String poolColdVKeyHex = null; // listen mode: pool cold vkey (hex) to authenticate the producer
    int listenPort = 3001;
    Integer windowHeaders = null; // default: k + margin
    Integer bodyCacheBlocks = null; // default: == windowHeaders (full-window cache, no refetch)
    int txBuffer = 1024; // 0 ⇒ chain fan-out only
    long reconnectBackoffMillis = 5_000;
    String bodyStore = "mem"; // mem (RAM, disk-free default) | disk (off-heap segment files)
    String bodyDir = null; // disk store dir; defaults below when --body-store disk
    boolean swarm =
        false; // #58 W8: join the fly diffusion swarm (header-follow the app's machines)

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--network" -> network = args[++i];
        case "--upstream" -> upstream = args[++i];
        case "--upstream-listen" -> upstreamListen = Integer.parseInt(args[++i]);
        case "--pool-cold-vkey" -> poolColdVKeyHex = args[++i];
        case "--swarm" -> swarm = true;
        case "--listen" -> listenPort = Integer.parseInt(args[++i]);
        case "--window-headers" -> windowHeaders = Integer.parseInt(args[++i]);
        case "--body-cache-blocks" -> bodyCacheBlocks = Integer.parseInt(args[++i]);
        case "--tx-buffer" -> txBuffer = Integer.parseInt(args[++i]);
        case "--reconnect-backoff-ms" -> reconnectBackoffMillis = Long.parseLong(args[++i]);
        case "--body-store" -> bodyStore = args[++i];
        case "--body-dir" -> bodyDir = args[++i];
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    // --upstream (dial, topology ii) and --upstream-listen (the producer dials in, topology i) are
    // mutually exclusive; --swarm (join the fly mesh) is additive. At least one source is required
    // —
    // a pure --swarm machine gets its chain from peer machines only (no direct upstream).
    if (upstream != null && upstreamListen != null) {
      throw new IllegalArgumentException(
          "--upstream <host:port> (dial) and --upstream-listen <port> (the producer dials in) are"
              + " mutually exclusive");
    }
    if (upstream == null && upstreamListen == null && !swarm) {
      throw new IllegalArgumentException(
          "one of --upstream <host:port>, --upstream-listen <port>, or --swarm is required");
    }
    if (upstreamListen != null && (poolColdVKeyHex == null || poolColdVKeyHex.length() != 64)) {
      throw new IllegalArgumentException(
          "--upstream-listen requires --pool-cold-vkey <64 hex chars> (the 32-byte pool cold vkey"
              + " the relay authenticates the dialing producer against)");
    }
    if (!bodyStore.equals("mem") && !bodyStore.equals("disk")) {
      throw new IllegalArgumentException("--body-store must be 'mem' or 'disk', got: " + bodyStore);
    }
    if (bodyStore.equals("disk") && bodyDir == null) {
      bodyDir = "db/relay-bodies"; // sensible default; on fly the entrypoint sets /data/bodies
    }

    // Reuse NetworkTarget for the magic (it imports only java.time — no crypto/ledger — so it does
    // not compromise the relay's crypto-free isolation) rather than duplicate the magic table here.
    long magic = NetworkTarget.resolve(network).magic();
    int k = securityParam(magic);
    int window = windowHeaders != null ? windowHeaders : k + WINDOW_MARGIN;
    int bodyCache = bodyCacheBlocks != null ? bodyCacheBlocks : window;

    // Resolve the upstream source: listen (topology i), dial (topology ii), or none (pure swarm).
    String upstreamHost = "";
    int upstreamPort = 0;
    int upstreamListenPort = 0;
    String coldVKeyHex = null;
    if (upstreamListen != null) {
      java.util.HexFormat.of().parseHex(poolColdVKeyHex); // fail fast on a malformed key
      upstreamListenPort = upstreamListen;
      coldVKeyHex = poolColdVKeyHex;
    } else if (upstream != null) {
      HostPort upstreamAddr = parseHostPort(upstream);
      upstreamHost = upstreamAddr.host();
      upstreamPort = upstreamAddr.port();
    }
    return new RelayService.Config(
        magic,
        upstreamHost,
        upstreamPort,
        listenPort,
        window,
        bodyCache,
        txBuffer,
        reconnectBackoffMillis,
        bodyStore,
        bodyDir,
        upstreamListenPort,
        coldVKeyHex,
        swarm);
  }

  private record HostPort(String host, int port) {}

  /**
   * Split {@code host:port} — IPv6-safe: {@code [ipv6]:port}, {@code [ipv6]}, a bare IPv6, or
   * host:port.
   */
  static HostPort parseHostPort(String spec) {
    if (spec.startsWith("[")) { // bracketed IPv6: [::1] or [::1]:3001
      int rb = spec.indexOf(']');
      if (rb < 0) {
        throw new IllegalArgumentException("malformed --upstream (missing ']'): " + spec);
      }
      String host = spec.substring(1, rb);
      boolean hasPort = rb + 1 < spec.length() && spec.charAt(rb + 1) == ':';
      return new HostPort(host, hasPort ? Integer.parseInt(spec.substring(rb + 2)) : 3001);
    }
    int colon = spec.indexOf(':');
    if (colon > 0 && colon == spec.lastIndexOf(':')) { // exactly one colon → host:port (IPv4 / DNS)
      return new HostPort(spec.substring(0, colon), Integer.parseInt(spec.substring(colon + 1)));
    }
    return new HostPort(spec, 3001); // bare host or bare IPv6 (multiple colons) → default N2N port
  }

  /** The security parameter k (the max rollback depth): Preview 432, preprod/mainnet 2160. */
  static int securityParam(long magic) {
    return magic == 2L ? 432 : 2160;
  }
}
