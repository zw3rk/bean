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
package com.zw3rk.bean.sentry.protocol;

import com.zw3rk.bean.network.protocols.relay.RelayServer;
import java.io.IOException;

/**
 * One network's <b>inbound</b> capture: a listener that accepts peers <em>dialing us</em> and
 * captures the mempool they push. This is the half outbound following cannot do — N2N TxSubmission2
 * is directional, so the connection <b>initiator (dialer) pushes</b> its mempool and the
 * <b>acceptor receives</b>; an outbound-only sentry sees blocks but no transactions. Here the
 * sentry is the acceptor (lode/plan/bean-sentry-componentize.md).
 *
 * <p>It reuses the shared {@link RelayServer} (the hardened N2N inbound server) with a {@link
 * CapturingTxConsumer} in place of a mempool and an {@link EmptyChainReader} (we have no chain to
 * serve — the empty ChainSync/BlockFetch responders just keep the dialing peer from tearing us
 * down). A dialing peer's tx-submission <em>provider</em> drives the supply into our consumer.
 *
 * <p>One consumer serves this network's inbound connections: the {@link SeenCache} is shared with
 * the network's outbound followers (network-wide body-fetch dedup), and — unlike the per-connection
 * outbound {@link PeerContext} — a single network-level inbound context suffices, since through a
 * proxy/NAT we do not see the dialing peer's real address anyway.
 */
public final class SentryInbound implements AutoCloseable {

  private final Network network;
  private final RelayServer relay;

  /**
   * @param network the network this listener speaks (fixes the handshake magic)
   * @param port the TCP port to listen on (0 ⇒ an ephemeral port, useful for tests)
   * @param sink where captured events/objects go
   * @param hmacSecret daily secret for the (network-level) inbound peer-id HMAC
   * @param hmacKeyId identifier of the current HMAC key
   * @param captureConfig the capture policy + txid-compute flag
   * @param seenTx the network's recent-txid cache (shared with its outbound followers)
   * @param knownSet the fleet bloom for global-dedup, or {@code null}
   * @param bodyCoordinator the body coordinator for global-dedup, or {@code null}
   */
  public SentryInbound(
      Network network,
      int port,
      SentryEventSink sink,
      byte[] hmacSecret,
      String hmacKeyId,
      CaptureConfig captureConfig,
      SeenCache seenTx,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator)
      throws IOException {
    this.network = network;
    PeerContext ctx =
        PeerContext.forPeer(network.tag(), "inbound", port, network.magic(), hmacSecret, hmacKeyId);
    CapturingTxConsumer consumer =
        new CapturingTxConsumer(
            sink,
            ctx,
            captureConfig.capturePolicy(),
            seenTx,
            captureConfig.computeTxId(),
            network.tag(),
            knownSet,
            bodyCoordinator);
    this.relay = new RelayServer(port, network.magic(), new EmptyChainReader(), consumer);
  }

  /** Begin accepting inbound peers (on a virtual thread). Returns immediately. */
  public void start() {
    relay.start();
  }

  /** The bound port (resolves the ephemeral port when constructed with {@code port = 0}). */
  public int port() {
    return relay.port();
  }

  /** The network this listener captures. */
  public Network network() {
    return network;
  }

  /** Inbound peers currently dialing us on this network (for the heartbeat). */
  public int inboundPeers() {
    return relay.activeConnections();
  }

  @Override
  public void close() {
    relay.close();
  }
}
