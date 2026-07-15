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

import com.zw3rk.bean.network.protocols.relay.LoadSheddable;
import com.zw3rk.bean.node.NetworkTarget;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Set;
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
   * Parse args and run until SIGTERM. If any {@code --net <network>:<spec>} is present this is
   * multi-network mode (one process, N {@link RelayService} instances via {@link
   * MultiNetworkRelay}); otherwise the legacy single-network path. Package-visible for delegation.
   */
  public static void run(String[] args) throws Exception {
    List<String> specs = netSpecs(args);
    if (!specs.isEmpty()) {
      runMulti(args);
    } else {
      runSingle(args);
    }
  }

  /**
   * Multi-network mode: build a {@link MultiNetworkRelay} from the {@code --net} specs, start it,
   * log one startup line per network, and run until SIGTERM.
   */
  private static void runMulti(String[] args) throws Exception {
    List<RelayService.Config> configs = parseNetConfigs(args);
    MultiNetworkRelay relay = new MultiNetworkRelay(configs);

    CountDownLatch shutdown = new CountDownLatch(1);
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  relay.close();
                  shutdown.countDown();
                },
                "relay-shutdown"));

    // Start-what-you-can (#101 A4): a net that fails to bind/start is skipped (LOUD), not fatal;
    // start() throws only if EVERY net fails. So iterate ONLY the started services — each carries
    // its own config, so no fragile index-pairing to the full configs list (which may be a superset
    // when a net was skipped).
    relay.start();
    List<RelayService> services = relay.services();
    for (RelayService service : services) {
      RelayService.Config cfg = service.config();
      if (cfg.upstreamListenPort() > 0) {
        System.out.printf(
            "🛰  relay[magic %d]: awaiting the producer's dial-in on :%d; fanning out on :%d%s%n",
            cfg.networkMagic(),
            service.upstreamListenPort(),
            service.listenPort(),
            cfg.swarm() ? " (swarm)" : "");
      } else {
        System.out.printf(
            "🛰  relay[magic %d]: following %s:%d; fanning out on :%d%s%n",
            cfg.networkMagic(),
            cfg.upstreamHost(),
            cfg.upstreamPort(),
            service.listenPort(),
            cfg.swarm() ? " (swarm)" : "");
      }
    }

    // Memory governor: on a constrained host (a fly 256 MB microVM) actively CAP + SHED the inbound
    // fan-out so the JVM's RSS stays under the kernel kill line — the sentry's proven 256 MB
    // approach
    // ported to the relay's inbound surface (its dominant off-heap driver is per-connection native
    // socket/mux buffers, not the heap). Inert on a large host (MemTotal high ⇒ targetForRss never
    // sheds) and when MemTotal is unreadable (macOS dev): enabled only when MemTotal is detectable
    // and
    // small. Poll-driven, so it never touches the serving hot path.
    long memTotal = readMemTotalBytes();
    if (memTotal > 0 && memTotal < GOVERNOR_MAX_MEMTOTAL_BYTES) {
      List<LoadSheddable> surfaces =
          services.stream()
              .map(RelayService::relayServer)
              .filter(Objects::nonNull)
              .map(r -> (LoadSheddable) r)
              .toList();
      if (!surfaces.isEmpty()) {
        new RelayMemoryGovernor(memTotal, GOVERNOR_FLOOR_PER_NET, surfaces).start();
        System.out.printf(
            "🧮 relay: memory governor active — MemTotal %dMiB, inbound floor %d/net (%d net%s)%n",
            memTotal / (1024 * 1024),
            GOVERNOR_FLOOR_PER_NET,
            surfaces.size(),
            surfaces.size() == 1 ? "" : "s");
      }
    }
    shutdown.await();
  }

  // Only govern on a constrained host: above this MemTotal the relay has ample headroom and the
  // governor would never shed, so skip the poll thread entirely. 1 GiB comfortably includes the fly
  // 256 MB microVM (~207 MiB MemTotal) and excludes real servers.
  private static final long GOVERNOR_MAX_MEMTOTAL_BYTES = 1L << 30;
  // Per-network inbound floor under peak RSS pressure. Below the ceiling but generous enough to
  // keep
  // the swarm + producer egress + a few external pullers connected while the spike rides out; the
  // governor restores toward the ceiling once RSS recovers.
  private static final int GOVERNOR_FLOOR_PER_NET = 24;

  /**
   * This host's total memory in bytes from {@code /proc/meminfo} (Linux), or {@code -1} where it is
   * unreadable (e.g. macOS dev) — matching the sentry governor's MemTotal basis for the shed
   * fractions. Fail-safe: never throws.
   */
  private static long readMemTotalBytes() {
    try {
      for (String line : Files.readAllLines(Path.of("/proc/meminfo"))) {
        if (line.startsWith("MemTotal:")) {
          String[] parts = line.trim().split("\\s+");
          return Long.parseLong(parts[1]) * 1024; // value is in kB
        }
      }
    } catch (Exception ignored) {
      // /proc absent or unreadable — the governor stays disabled
    }
    return -1;
  }

  /** Single-network mode (the legacy {@code --network}/{@code --upstream} path), unchanged. */
  private static void runSingle(String[] args) throws Exception {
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
        "    window %d headers, bodies=%s%s, tx-buffer %d / %d bytes%n",
        config.windowHeaders(),
        config.bodyStore(),
        "disk".equals(config.bodyStore())
            ? " (" + config.bodyDir() + ")"
            : " (cache " + config.bodyCacheBlocks() + ")",
        config.txBuffer(),
        config.txBufferMaxBytes());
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
    long txBufferMaxBytes = RelayTxForwarder.DEFAULT_MAX_BUFFERED_BYTES;
    long reconnectBackoffMillis = 5_000;
    String bodyStore = "mem"; // mem (RAM, disk-free default) | disk (off-heap segment files)
    String bodyDir = null; // disk store dir; defaults below when --body-store disk
    boolean swarm =
        false; // #58 W8: join the fly diffusion swarm (header-follow the app's machines)
    String advertise =
        null; // the public host:port this relay advertises about itself (PeerSharing)
    String bootstrap = null; // #89: host:port|… of public relays to DIAL for PeerSharing discovery
    boolean proxyProto = false; // #96: expect a PROXY header on the fan-out (behind the fly proxy)

    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--network" -> network = args[++i];
        case "--upstream" -> upstream = args[++i];
        case "--upstream-listen" -> upstreamListen = Integer.parseInt(args[++i]);
        case "--pool-cold-vkey" -> poolColdVKeyHex = args[++i];
        case "--bootstrap" -> bootstrap = args[++i];
        case "--swarm" -> swarm = true;
        case "--proxy-proto" -> proxyProto = true;
        case "--advertise" -> advertise = args[++i];
        case "--listen" -> listenPort = Integer.parseInt(args[++i]);
        case "--window-headers" -> windowHeaders = Integer.parseInt(args[++i]);
        case "--body-cache-blocks" -> bodyCacheBlocks = Integer.parseInt(args[++i]);
        case "--tx-buffer" -> txBuffer = Integer.parseInt(args[++i]);
        case "--tx-buffer-max-bytes" -> txBufferMaxBytes = Long.parseLong(args[++i]);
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
    // Resolve the upstream source: listen (topology i), dial (topology ii), or none (pure swarm).
    String upstreamHost = "";
    int upstreamPort = 0;
    int upstreamListenPort = 0;
    String coldVKeyHex = null;
    if (upstreamListen != null) {
      HexFormat.of().parseHex(poolColdVKeyHex); // fail fast on a malformed key
      upstreamListenPort = upstreamListen;
      coldVKeyHex = poolColdVKeyHex;
    } else if (upstream != null) {
      HostPort upstreamAddr = parseHostPort(upstream);
      upstreamHost = upstreamAddr.host();
      upstreamPort = upstreamAddr.port();
    }
    return deriveConfig(
        network,
        null, // single-network path: magic resolved from the --network name (no explicit override)
        upstreamHost,
        upstreamPort,
        upstreamListenPort,
        coldVKeyHex,
        listenPort,
        windowHeaders,
        bodyCacheBlocks,
        txBuffer,
        txBufferMaxBytes,
        reconnectBackoffMillis,
        bodyStore,
        bodyDir,
        swarm,
        advertise,
        bootstrap,
        proxyProto);
  }

  /**
   * Apply the standard per-network derivation to already-resolved raw values, producing a {@link
   * RelayService.Config}: validate + default the body store; use {@code explicitMagic} when given
   * (a custom network's magic, e.g. leios/164) else resolve the magic via {@link NetworkTarget} (it
   * imports only {@code java.time} — no crypto/ledger — so it does not compromise the relay's
   * crypto-free isolation); derive k via {@link #securityParam}; default the window to {@code k +
   * }{@value #WINDOW_MARGIN} and the body cache to the full window. Shared by the single-network
   * {@code --network} path and every {@code --net} spec so the defaults never drift between the two
   * modes.
   */
  private static RelayService.Config deriveConfig(
      String network,
      Long explicitMagic,
      String upstreamHost,
      int upstreamPort,
      int upstreamListenPort,
      String coldVKeyHex,
      int listenPort,
      Integer windowHeaders,
      Integer bodyCacheBlocks,
      int txBuffer,
      long txBufferMaxBytes,
      long reconnectBackoffMillis,
      String bodyStore,
      String bodyDir,
      boolean swarm,
      String advertise,
      String bootstrap,
      boolean expectProxyHeader) {
    if (!bodyStore.equals("mem") && !bodyStore.equals("disk")) {
      throw new IllegalArgumentException("body-store must be 'mem' or 'disk', got: " + bodyStore);
    }
    if (txBuffer < 0) {
      throw new IllegalArgumentException("tx-buffer must be >= 0, got: " + txBuffer);
    }
    if (txBufferMaxBytes < 1) {
      throw new IllegalArgumentException(
          "tx-buffer-max-bytes must be >= 1, got: " + txBufferMaxBytes);
    }
    String dir = bodyDir;
    if (bodyStore.equals("disk") && dir == null) {
      dir = "db/relay-bodies"; // sensible default; on fly the entrypoint sets /data/bodies
    }
    long magic = explicitMagic != null ? explicitMagic : NetworkTarget.resolve(network).magic();
    int k = securityParam(magic);
    int window = windowHeaders != null ? windowHeaders : k + WINDOW_MARGIN;
    int bodyCache = bodyCacheBlocks != null ? bodyCacheBlocks : window;
    return new RelayService.Config(
        magic,
        upstreamHost,
        upstreamPort,
        listenPort,
        window,
        bodyCache,
        txBuffer,
        txBufferMaxBytes,
        reconnectBackoffMillis,
        bodyStore,
        dir,
        upstreamListenPort,
        coldVKeyHex,
        swarm,
        advertise,
        bootstrap,
        expectProxyHeader);
  }

  // ---- multi-network mode: --net <network>:<key=value,...> ------------------------------------

  /**
   * Collect the {@code --net <spec>} argument values. Returns an empty list when no {@code --net}
   * is present (⇒ single-network mode). When at least one {@code --net} is present this is
   * multi-network mode, in which the <b>only</b> permitted arguments are {@code --net <spec>}
   * pairs: any legacy single-network flag (e.g. {@code --network}, {@code --upstream}) is rejected
   * — it is one mode or the other, never both.
   */
  static List<String> netSpecs(String[] args) {
    boolean hasNet = false;
    for (String arg : args) {
      if (arg.equals("--net")) {
        hasNet = true;
        break;
      }
    }
    if (!hasNet) {
      return List.of();
    }
    List<String> specs = new ArrayList<>();
    for (int i = 0; i < args.length; i++) {
      if (args[i].equals("--net")) {
        if (i + 1 >= args.length) {
          throw new IllegalArgumentException("--net requires a <network>:<key=value,...> spec");
        }
        specs.add(args[++i]);
      } else {
        throw new IllegalArgumentException(
            "--net (multi-network mode) cannot be mixed with legacy single-network flags; got: "
                + args[i]);
      }
    }
    return specs;
  }

  /**
   * Parse the {@code --net} specs into one {@link RelayService.Config} per network, enforcing that
   * every fan-out ({@code listen}) and {@code upstream-listen} port is unique across the whole
   * process (port {@code 0} = ephemeral is treated as non-conflicting, for tests). Package-visible
   * + side-effect-free so it is unit-testable.
   *
   * @throws IllegalArgumentException if there are no specs, a port collides, or a spec is malformed
   */
  static List<RelayService.Config> parseNetConfigs(String[] args) {
    List<String> specs = netSpecs(args);
    if (specs.isEmpty()) {
      throw new IllegalArgumentException("multi-network mode requires at least one --net spec");
    }
    List<RelayService.Config> configs = new ArrayList<>(specs.size());
    Set<Integer> usedPorts = new HashSet<>();
    for (String spec : specs) {
      RelayService.Config cfg = parseNetSpec(spec);
      for (int port : new int[] {cfg.listenPort(), cfg.upstreamListenPort()}) {
        if (port != 0 && !usedPorts.add(port)) {
          throw new IllegalArgumentException(
              "--net port "
                  + port
                  + " is used by more than one network (every listen and upstream-listen port must"
                  + " be unique across the process)");
        }
      }
      configs.add(cfg);
    }
    return configs;
  }

  /**
   * Parse one {@code --net} spec — {@code <network>:listen=<port>,upstream-listen=<port>,
   * pool-cold-vkey=<hex>[,upstream=<host:port>][,swarm][,proxy-proto][,advertise=<host:port>]
   * [,window-headers=<n>][,body-store=mem|disk][,body-dir=<path>][,tx-buffer=<n>]
   * [,tx-buffer-max-bytes=<n>][,magic=<n>]} — into a {@link RelayService.Config}. {@code magic=<n>}
   * sets the network magic explicitly for a custom network (e.g. {@code leios}, magic 164) that
   * {@link NetworkTarget} does not know; otherwise the magic is resolved from the {@code <network>}
   * name. {@code listen} is required; exactly one of {@code upstream-listen} / {@code upstream} is
   * required; {@code pool-cold-vkey} (64 hex chars) is required iff {@code upstream-listen}; {@code
   * advertise} is the public {@code host:port} this relay advertises about itself via PeerSharing;
   * {@code swarm} is a valueless flag; the rest are optional and default to the single-network
   * defaults.
   */
  static RelayService.Config parseNetSpec(String spec) {
    int colon = spec.indexOf(':'); // network name has no colon (host:port lives in a value)
    if (colon < 0) {
      throw new IllegalArgumentException(
          "--net spec must be <network>:<key=value,...>, got: " + spec);
    }
    String network = spec.substring(0, colon);
    String rest = spec.substring(colon + 1);

    Integer listen = null;
    Integer upstreamListen = null;
    String upstream = null;
    String poolColdVKeyHex = null;
    boolean swarm = false;
    boolean proxyProto = false; // #96: expect a PROXY header on the fan-out (behind the fly proxy)
    String advertise = null; // public host:port this relay advertises about itself (PeerSharing)
    String bootstrap = null; // #89: host:port|… of public relays to DIAL for PeerSharing discovery
    Integer windowHeaders = null;
    int txBuffer = 1024; // matches the single-network default
    long txBufferMaxBytes = RelayTxForwarder.DEFAULT_MAX_BUFFERED_BYTES;
    String bodyStore = "mem";
    String bodyDir = null;
    Long magic = null; // optional magic=<n> override for a custom network (e.g. leios / 164)

    for (String token : rest.split(",")) {
      if (token.isEmpty()) {
        continue;
      }
      if (token.equals("swarm")) { // a valueless flag
        swarm = true;
        continue;
      }
      if (token.equals("proxy-proto")) { // #96: valueless flag — this fan-out is fly-proxied
        proxyProto = true;
        continue;
      }
      int eq = token.indexOf('=');
      if (eq < 0) {
        throw new IllegalArgumentException(
            "--net " + network + ": expected key=value or 'swarm', got: " + token);
      }
      String key = token.substring(0, eq);
      String value = token.substring(eq + 1);
      switch (key) {
        case "listen" -> listen = Integer.parseInt(value);
        case "upstream-listen" -> upstreamListen = Integer.parseInt(value);
        case "upstream" -> upstream = value;
        case "pool-cold-vkey" -> poolColdVKeyHex = value;
        case "advertise" -> advertise = value;
        case "bootstrap" -> bootstrap = value;
        case "window-headers" -> windowHeaders = Integer.parseInt(value);
        case "tx-buffer" -> txBuffer = Integer.parseInt(value);
        case "tx-buffer-max-bytes" -> txBufferMaxBytes = Long.parseLong(value);
        case "body-store" -> bodyStore = value;
        case "body-dir" -> bodyDir = value;
        case "magic" -> magic = Long.parseLong(value);
        default ->
            throw new IllegalArgumentException("--net " + network + ": unknown key '" + key + "'");
      }
    }

    if (listen == null) {
      throw new IllegalArgumentException("--net " + network + ": 'listen=<port>' is required");
    }
    boolean hasUpstream = upstream != null;
    boolean hasUpstreamListen = upstreamListen != null;
    if (hasUpstream == hasUpstreamListen) {
      throw new IllegalArgumentException(
          "--net "
              + network
              + ": exactly one of 'upstream-listen=<port>' or 'upstream=<host:port>' is required");
    }
    if (hasUpstreamListen && (poolColdVKeyHex == null || poolColdVKeyHex.length() != 64)) {
      throw new IllegalArgumentException(
          "--net "
              + network
              + ": 'upstream-listen' requires 'pool-cold-vkey=<64 hex chars>' (the 32-byte pool"
              + " cold vkey the relay authenticates the dialing producer against)");
    }

    // Resolve the upstream source for this network (mirrors the single-network path).
    String upstreamHost = "";
    int upstreamPort = 0;
    int upstreamListenPort = 0;
    String coldVKeyHex = null;
    if (hasUpstreamListen) {
      HexFormat.of().parseHex(poolColdVKeyHex); // fail fast on a malformed key
      upstreamListenPort = upstreamListen;
      coldVKeyHex = poolColdVKeyHex;
    } else {
      HostPort addr = parseHostPort(upstream);
      upstreamHost = addr.host();
      upstreamPort = addr.port();
    }
    return deriveConfig(
        network,
        magic, // explicit magic=<n> override (null ⇒ resolve the magic from the network name)
        upstreamHost,
        upstreamPort,
        upstreamListenPort,
        coldVKeyHex,
        listen,
        windowHeaders,
        null, // body cache defaults to the full window (not exposed in the --net grammar)
        txBuffer,
        txBufferMaxBytes,
        5_000L, // reconnect backoff: the single-network default (not exposed in the --net grammar)
        bodyStore,
        bodyDir,
        swarm,
        advertise,
        bootstrap,
        proxyProto);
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
