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
package com.zw3rk.bean.node;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.MempoolTxConsumer;
import com.zw3rk.bean.node.relay.MempoolTxProvider;
import com.zw3rk.bean.node.relay.N2nDuplex;
import com.zw3rk.bean.node.relay.RelayAuthCert;
import com.zw3rk.bean.node.relay.RelayEgressAuth;
import com.zw3rk.bean.node.relay.RelayEgressStatus;
import com.zw3rk.bean.node.relay.RelayProducerHealthGate;
import com.zw3rk.bean.node.relay.RelayUpstreamClient;
import com.zw3rk.bean.storage.ChainDb;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Relay-egress client wiring for {@link FullNodeMain}: dials each configured {@code --relay}
 * fan-out over the AUTHENTICATED relay-egress link (serving our chain + draining forged-block
 * pushes), and — for a producer that fronts an owned relay — the startup health gate that waits for
 * the relay fan-out to carry the producer tip before block production is allowed. Extracted
 * verbatim from the composition root to keep {@code main()} small (REUSE-3, 2026-07-13 deep
 * review); the boot order, threads, fail-open behaviour, and objects are exactly as they were
 * inline.
 */
final class RelayClientWiring {
  private static final System.Logger LOG = System.getLogger(RelayClientWiring.class.getName());

  private RelayClientWiring() {}

  /**
   * Back-compat 7-arg overload (no Leios vote layer): delegates with {@code leiosVotes = null},
   * i.e. byte-for-byte the pre-A8 behaviour. Keeps {@link RelayClientWiringTest}'s direct calls
   * source-compatible.
   */
  static void startRelayClients(
      NodeConfig cfg,
      NetworkTarget target,
      ChainDb chainDb,
      Mempool mempool,
      DiffusionObserver diffusion,
      PendingHeaderBuffer announceBuffer,
      com.zw3rk.bean.node.relay.RelayBlockPushClient.BlockSource pushSource)
      throws java.io.IOException {
    startRelayClients(cfg, target, chainDb, mempool, diffusion, announceBuffer, pushSource, null);
  }

  /**
   * The serve spec of one relay-egress link. Split out of {@link #startRelayClients} so the wiring
   * (notably ZD106: pushed txs are tagged with the live tip era) is observable without dialing.
   */
  static RelayUpstreamClient.ServeSpec egressServeSpec(
      String dialHost,
      int port,
      long magic,
      byte[] authSecret,
      RelayAuthCert cert,
      ChainDbChainReader backfillReader,
      Mempool mempool,
      DiffusionObserver diffusion,
      RelayEgressStatus egressStatus,
      com.zw3rk.bean.node.relay.RelayBlockPushClient.BlockSource pushSource,
      Supplier<LeiosServable> leiosVotes,
      ChainDb chainDb) {
    return new RelayUpstreamClient.ServeSpec(
        dialHost,
        port,
        magic,
        authSecret,
        cert,
        backfillReader,
        new N2nDuplex.TxSide(new MempoolTxProvider(mempool), new MempoolTxConsumer(mempool)),
        () -> true,
        // Short base (jittered, doubling only over dials that never came up, see
        // RelayUpstreamClient.backoffMillis): the producer's only egress path is this link, so
        // every second down is a late block.
        500,
        // A2: instrument the relay egress so a relay pulling our forged block records
        // RELAY_EGRESS announce/pull timings (forge-diffusion relay_* columns).
        diffusion,
        // P3.2 (6.3): the egress-health status this serve loop keeps current.
        egressStatus,
        // SW-2 (#172): push each forged block over this authenticated duplex (flag-gated).
        pushSource,
        // PLAN-RELAY-leios-carriage.md §A8: votes-only Leios layer (flag-gated).
        leiosVotes,
        // ZD106: tag pushed txs with the live tip era, not a fixed Conway.
        NodeFollower.cachedEraIndexSupplier(chainDb));
  }

  static void startRelayClients(
      NodeConfig cfg,
      NetworkTarget target,
      ChainDb chainDb,
      Mempool mempool,
      DiffusionObserver diffusion,
      // #169 (Lat-1): the shared opportunistic-announce buffer, consulted by the backfill reader
      // served over our authenticated relay-egress link (the fly relay is a key puller of our
      // forged blocks). Null ⇒ fast path off.
      PendingHeaderBuffer announceBuffer,
      // #172 (SW-2): the trusted block-push source drained by each relay's RelayBlockPushClient
      // over
      // the SAME authenticated duplex — pushing each forged block the instant it forges. Null (or
      // the bean.relay.blockPush flag off) ⇒ no push, the pure pull path byte-for-byte.
      com.zw3rk.bean.node.relay.RelayBlockPushClient.BlockSource pushSource,
      // PLAN-RELAY-leios-carriage.md §2.1.A/§A8: re-read per connection (the real Leios store is
      // built ~2000 lines after this call, in FullNodeMain) — null, or a supplier returning null,
      // or the cardano.bean.leios.relay.serveVotes flag off, all keep every relay link byte-for-
      // byte unchanged.
      Supplier<LeiosServable> leiosVotes)
      throws java.io.IOException {
    startRelayClients(
        cfg, target, chainDb, mempool, diffusion, announceBuffer, null, pushSource, leiosVotes);
  }

  /**
   * Full relay-egress wiring with the P0 tentative-header pipelining (the shared per-{@link ChainDb}
   * instance built in {@code StorageStage}, also published into by the multi-peer follower). The
   * backfill reader consults it so the relay is rolled a tentative header forward pre-commit. Null
   * ⇒ the pre-P0 pure post-commit serve path.
   */
  static void startRelayClients(
      NodeConfig cfg,
      NetworkTarget target,
      ChainDb chainDb,
      Mempool mempool,
      DiffusionObserver diffusion,
      // #169 (Lat-1): the shared opportunistic-announce buffer (null ⇒ fast path off).
      PendingHeaderBuffer announceBuffer,
      // P0: the shared tentative-header pipelining (null ⇒ pre-P0 post-commit serve).
      com.zw3rk.bean.node.relay.TentativeHeaderPipelining tentativePipelining,
      // #172 (SW-2): the trusted block-push source (null or flag off ⇒ pure pull path).
      com.zw3rk.bean.node.relay.RelayBlockPushClient.BlockSource pushSource,
      // PLAN-RELAY-leios-carriage.md §2.1.A/§A8: re-read per connection (null ⇒ unchanged).
      Supplier<LeiosServable> leiosVotes)
      throws java.io.IOException {
    if (cfg.relays().isEmpty()) {
      return;
    }
    // The reader served over our AUTHENTICATED relay-follow link backfills: a snapshot-based
    // producer does not hold genesis, so a strict reader would refuse the relay's origin intersect
    // and leave the relay's window empty until our next forged block (#33). The backfill reader
    // honestly serves our recent settled chain as the origin-successor so the relay fills its
    // window
    // immediately. This is OUR authenticated link only — the public RelayServer / N2C path keep the
    // ADR-0020-strict reader.
    ChainDbChainReader backfillReader =
        new ChainDbChainReader(
            chainDb, /* relayBackfill= */ true, announceBuffer, tentativePipelining);
    long magic = target.magic();
    // RELAY-4: the relay-auth cert gates ONLY relay egress, so a stale/garbage/legacy-v1 cert must
    // never crash the whole producer. RelayEgressAuth.load is fail-open — it decodes + magic-checks
    // the cert and, on ANY failure (missing flag, unreadable file, bad hex, v1/garbage cert), logs
    // a
    // 🔐 ALARM and returns empty instead of throwing. An empty result ⇒ we skip ALL egress here and
    // keep the node up (forging + follow + N2C all continue), the symmetric of the relay's own
    // reject-and-continue — and the fix for the documented lockstep-deploy crash-loop footgun.
    Optional<RelayEgressAuth> egressAuth =
        RelayEgressAuth.load(cfg.relayAuthSkey(), cfg.relayAuthCert(), magic);
    if (egressAuth.isEmpty()) {
      return; // ALARM already logged by load(); no valid egress cert ⇒ serve no relay, stay up.
    }
    byte[] authSecret = egressAuth.get().authSecret();
    RelayAuthCert cert = egressAuth.get().cert();
    for (String relay : cfg.relays()) {
      // RELAY-4 (per-relay, symmetric): a single malformed --relay entry (or a dial-setup failure)
      // must not take down the other relays or the node. Name it, skip it, keep serving the rest.
      try {
        int c = relay.lastIndexOf(':');
        if (c <= 0) {
          throw new IllegalArgumentException("--relay must be host:port, got: " + relay);
        }
        String host = relay.substring(0, c);
        if (host.startsWith("[") && host.endsWith("]")) {
          host = host.substring(1, host.length() - 1); // bracketed IPv6
        }
        int port = relayPort(relay, c);
        final String dialHost = host;
        // P3.2 (6.3): a per-relay egress-health status the serve loop updates (UP/served/DOWN); the
        // loop emits a 📤 heartbeat + a sustained-DOWN ALARM off it, making a dead egress visible.
        RelayEgressStatus egressStatus = new RelayEgressStatus(dialHost, port, System.nanoTime());
        Thread.ofVirtual()
            .name("relay-client-" + relay)
            // WS78: node-wide: the egress loop redials on a RuntimeException; anything else halts.
            .uncaughtExceptionHandler(NodeFatal.HANDLER)
            .start(
                () ->
                    RelayUpstreamClient.serve(
                        egressServeSpec(
                            dialHost,
                            port,
                            magic,
                            authSecret,
                            cert,
                            backfillReader,
                            mempool,
                            diffusion,
                            egressStatus,
                            pushSource,
                            leiosVotes,
                            chainDb),
                        LeiosBootWiring.wireOf(
                            com.zw3rk.bean.ledger.conway.LeiosPrototype.active())));
        LOG.log(
            System.Logger.Level.INFO,
            String.format("📤 topology (i): dialing relay %s — serving our chain", relay));
      } catch (RuntimeException badRelay) {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "🔐 [relay-auth] ALARM: skipping relay egress to %s: %s — other relays + the node"
                    + " stay up (RELAY-4)",
                relay, badRelay));
      }
    }
  }

  /**
   * AD31: the port of a {@code host:port} {@code --relay} entry, whose last colon is at {@code
   * colon}. The same 1..65535 check the sibling dial path enforces ({@code
   * OutboundPeerSessions.parseHostPort}): an out-of-range port throws, so the RELAY-4 per-relay
   * catch skips the entry with its alarm instead of spawning a thread that redials it forever.
   */
  static int relayPort(String relay, int colon) {
    int port = Integer.parseInt(relay.substring(colon + 1));
    if (port < 1 || port > 65_535) {
      throw new IllegalArgumentException("--relay port out of range 1..65535: " + relay);
    }
    return port;
  }

  /**
   * Back-compat 4-arg overload: the FAIL path terminates the process, exactly as before this seam
   * was made injectable (see the 5-arg overload). {@link FullNodeMain}'s call site is untouched.
   */
  static AtomicBoolean startRelayProducerHealthGate(
      NodeConfig cfg, NetworkTarget target, ChainDbChainReader reader, AtomicBoolean running) {
    return startRelayProducerHealthGate(cfg, target, reader, running, () -> System.exit(1));
  }

  static AtomicBoolean startRelayProducerHealthGate(
      NodeConfig cfg,
      NetworkTarget target,
      ChainDbChainReader reader,
      AtomicBoolean running,
      // Injectable FAIL-path action, so a test can observe the FAIL path instead of it killing the
      // test JVM. Production always passes () -> System.exit(1) via the 4-arg overload above.
      Runnable onFatal) {
    AtomicBoolean ready = new AtomicBoolean(!cfg.producerMode() || cfg.relayHealth().isEmpty());
    if (!cfg.producerMode() || cfg.relayHealth().isEmpty()) {
      return ready;
    }
    long timeoutSeconds = Math.max(1L, cfg.relayHealthTimeoutSeconds());
    Duration startupTimeout = Duration.ofSeconds(timeoutSeconds);
    Duration probeTimeout = Duration.ofSeconds(Math.min(8L, timeoutSeconds));
    Thread.ofVirtual()
        .name("relay-producer-health-gate")
        // WS78: node-wide: an unhandled failure halts.
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(
            () -> {
              LOG.log(
                  System.Logger.Level.INFO,
                  String.format(
                      "🩺 [relay-gate] waiting up to %ds for relay fan-out(s) %s to carry the"
                          + " producer tip",
                      timeoutSeconds, cfg.relayHealth()));
              RelayProducerHealthGate.Verdict verdict =
                  RelayProducerHealthGate.waitForHealthy(
                      cfg.relayHealth(),
                      target.magic(),
                      () -> reader.tip().point(),
                      startupTimeout,
                      probeTimeout,
                      Duration.ofSeconds(2),
                      detail ->
                          LOG.log(
                              System.Logger.Level.WARNING, "🩺 [relay-gate] pending: " + detail));
              if (verdict.healthy()) {
                ready.set(true);
                LOG.log(System.Logger.Level.INFO, "🩺 [relay-gate] PASS: " + verdict.detail());
                return;
              }
              running.set(false);
              LOG.log(System.Logger.Level.WARNING, "🩺 [relay-gate] FAIL: " + verdict.detail());
              onFatal.run();
            });
    return ready;
  }
}
