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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.handshake.PeerConnectionException;
import com.zw3rk.bean.network.protocols.handshake.PeerConnector;
import com.zw3rk.bean.network.protocols.keepalive.KeepAlive;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import com.zw3rk.bean.network.protocols.keepalive.RttTracker;
import java.util.function.BooleanSupplier;
import java.util.function.IntSupplier;

/**
 * Outbound dial/setup/session ownership for {@link MultiPeerFollower#tcpFactory} — address parsing,
 * the TCP + handshake dial, handshake-refusal mapping, consumer registration, the duplex responder
 * bundle, the ChainSync/BlockFetch/KeepAlive clients, the KeepAlive thread, and the
 * failed-construction cleanup. The follower keeps only the {@link MultiPeerFollower.PeerSession}
 * adapter (including the budgeted-fetch {@code fetchRange} delegation the DEF-6a guard pins to
 * {@code MultiPeerFollower.java}) and the close ordering below.
 *
 * <p>Package-private: the public {@code MultiPeerFollower.tcpFactory} overloads stay the only entry
 * points, so existing wiring and tests require no changes.
 */
final class OutboundPeerSessions {

  // The logger identity stays MultiPeerFollower's: the KeepAlive probe line below must keep
  // attributing to the follower.
  private static final System.Logger LOG = System.getLogger(MultiPeerFollower.class.getName());

  /**
   * KeepAlive probe interval (the relay resets a connection idle on KeepAlive past ~97 s).
   */

  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;

  /**
   * CN129: the FIRST probe cookie, uniform over word16 like the reference ({@code keepAliveClient}
   * draws every cookie, including the first, at random — {@code
   * ouroboros-network/lib/Ouroboros/Network/KeepAlive.hs}). A constant first cookie was a
   * deterministic node fingerprint in the first MsgKeepAlive bytes. Later probes use {@link
   * KeepAlive#nextCookie}.
   */
  static int firstKeepAliveCookie() {
    return java.util.concurrent.ThreadLocalRandom.current().nextInt(0x10000);
  }

  /**
   * Steady-state read timeout for outbound diffusion connections (#61). Shorter than the mux
   * default (135 s) so a dead peer holding a serving slot is reaped fast — the orphan RCA (#60) saw
   * a near- dead connection linger ~73 s with the network meanwhile winning a height race. With
   * KeepAlive probes every {@link #KEEP_ALIVE_INTERVAL_MILLIS} (20 s), the Bearer [REDACTED] a
   * response well within this window on any live peer, so 60 s (3 cycles) reaps the dead without
   * dropping the healthy.
   */
  private static final int OUTBOUND_READ_TIMEOUT_MILLIS = 60_000;

  private OutboundPeerSessions() {}

  /**
   * An opened outbound peer connection: the ChainSync/BlockFetch clients the {@link
   * MultiPeerFollower.PeerSession} adapter delegates to, plus the owned close.
   */
  static final class Connection {
    private final Mux mux;
    private final String peerId;
    private final ChainSyncClient chainSync;
    private final BlockFetchClient blockFetch;
    private final ConsumerRegistry consumers;
    private final ChainReader reader;

    Connection(
        Mux mux,
        String peerId,
        ChainSyncClient chainSync,
        BlockFetchClient blockFetch,
        ConsumerRegistry consumers,
        ChainReader reader) {
      this.mux = mux;
      this.peerId = peerId;
      this.chainSync = chainSync;
      this.blockFetch = blockFetch;
      this.consumers = consumers;
      this.reader = reader;
    }

    ChainSyncClient chainSync() {
      return chainSync;
    }

    BlockFetchClient blockFetch() {
      return blockFetch;
    }

    /** Drop the consumer registration, then close the mux (paired with connect-time register). */
    void close() {
      // #48: drop this consumer before closing the mux (paired with the register above). Only
      // when a registry is wired and this connection served our chain.
      if (consumers != null && reader != null) {
        consumers.unregister(peerId);
      }
      mux.close();
    }
  }

  /**
   * ZD161: a peer address that is not {@code host:port}. Permanent for that entry — re-dialling the
   * identical string can never succeed — so the multi-peer follower bans it rather than treating
   * it as a routine network drop.
   */
  static final class MalformedPeerAddressException extends RuntimeException {
    MalformedPeerAddressException(String address) {
      super("malformed peer address (expected host:port): \"" + address + "\"");
    }
  }

  record HostPort(String host, int port) {}

  /** Split {@code host:port}; a missing host, missing/unparsable/out-of-range port is refused. */
  static HostPort parseHostPort(String address) {
    int colon = address == null ? -1 : address.lastIndexOf(':');
    if (colon <= 0 || colon == address.length() - 1) {
      throw new MalformedPeerAddressException(address);
    }
    int port;
    try {
      port = Integer.parseInt(address.substring(colon + 1));
    } catch (NumberFormatException e) {
      throw new MalformedPeerAddressException(address);
    }
    if (port < 1 || port > 65_535) {
      throw new MalformedPeerAddressException(address);
    }
    return new HostPort(address.substring(0, colon), port);
  }

  static Connection connect(
      String address,
      long networkMagic,
      ChainReader reader,
      com.zw3rk.bean.ledger.conway.Mempool mempool,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers,
      RttTracker rttTracker,
      IntSupplier diffuseEraIndex,
      BooleanSupplier shedding) {
    return connect(
        address,
        networkMagic,
        reader,
        mempool,
        diffusion,
        consumers,
        rttTracker,
        diffuseEraIndex,
        shedding,
        true);
  }

  /**
   * As above; {@code trustable} is whether the operator configured this peer. A peer that is not
   * gets upstream's per-state ChainSync timeouts (ZD222, {@code ChainSyncTimeouts}); a trustable
   * one keeps the unbounded post-AwaitReply wait.
   */
  static Connection connect(
      String address,
      long networkMagic,
      ChainReader reader,
      com.zw3rk.bean.ledger.conway.Mempool mempool,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers,
      RttTracker rttTracker,
      IntSupplier diffuseEraIndex,
      BooleanSupplier shedding,
      boolean trustable) {
    HostPort target = parseHostPort(address);
    String host = target.host();
    int port = target.port();
    Mux mux;
    try {
      mux =
          PeerConnector.connect(
                  host,
                  port,
                  10_000,
                  OUTBOUND_READ_TIMEOUT_MILLIS,
                  networkMagic,
                  // DIFF-1: we ALSO serve our chain on this outbound connection (N2nDuplex
                  // below), so declare InitiatorAndResponder — otherwise the relay is told we
                  // don't serve and never ChainSyncs our forged blocks back (the cause of 0
                  // outbound pulls).
                  false,
                  // #131: advertise PeerSharingEnabled so the peer is willing to SHARE our
                  // address with others — more nodes discover and follow us, so our forged
                  // blocks reach more peers (the diffusion-reach lever). The inbound RelayServer
                  // advertises + serves the responder to match.
                  1)
              .mux();
      // Stage 3 (PQ prototype): PQ chain-sync ingress on this mux only while the genesis
      // pqCrypto gate is enabled (a no-op on classical networks).
      com.zw3rk.bean.node.pq.PqNodeGate.applyTo(mux);
    } catch (PeerConnectionException e) {
      // #130: a wrong-network / version-data mismatch (e.g. a Preview-registered DNS relay that
      // actually serves preprod) will refuse every retry — ban it so ledger-peer churn stops
      // re-dialing it. A transient refusal stays a routine reconnectable disconnect.
      String refusal = String.valueOf(e.result());
      if (PeerBanPolicy.banOnHandshakeRefusal(refusal)) {
        throw new WrongNetworkPeerException(address, refusal);
      }
      throw new ProtocolException("handshake refused by " + address + ": " + e.result());
    }
    // Diffusion: serve our chain + push/pull the mempool over this same connection (Stage 1).
    // Wrap the reader per-connection so this peer pulling our blocks is logged (diffusion
    // signal). #48: also track it as a chain consumer keyed by the connection id (the peer
    // label),
    // registered now the handshake is up and unregistered when the returned Connection closes.
    String peerId = "outbound:" + address;
    // WS81 item 4: everything from the consumer registration to the returned session is one unit.
    // Only the returned session's close() unregisters the consumer and closes the mux, so a dial
    // that fails in between (the peer drops before the KeepAlive probe answers — the common case
    // — or an Error) unregisters and closes here; it left the connection registered as a chain
    // consumer for good, with the duplex responders still serving on an unowned mux.
    ChainSyncClient chainSync;
    BlockFetchClient blockFetch;
    KeepAliveClient keepAlive;
    try {
      if (reader != null) {
        if (consumers != null) {
          consumers.register(peerId);
        }
        ChainReader served =
            new com.zw3rk.bean.node.relay.LoggingChainReader(reader, peerId, diffusion);
        if (consumers != null) {
          served = new ConsumerTrackingChainReader(served, peerId, consumers);
        }
        com.zw3rk.bean.node.relay.N2nDuplex.start(
            mux,
            served,
            new com.zw3rk.bean.node.relay.N2nDuplex.TxSide(
                new com.zw3rk.bean.node.relay.MempoolTxProvider(mempool, shedding),
                new com.zw3rk.bean.node.relay.MempoolTxConsumer(mempool)),
            diffuseEraIndex);
      }
      chainSync = ChainSyncClient.forPeer(mux.channel(MiniProtocolId.CHAIN_SYNC), trustable);
      blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
      // Keep the connection alive across a long catch-up: the relay resets a connection whose
      // KeepAlive timer expires (~97 s) even while ChainSync/BlockFetch are busy — KeepAlive is a
      // separate mini-protocol with its own timer. Probe initially + periodically on a virtual
      // thread (mirrors NodeFollower); it ends when probe() throws on the connection's drop.
      keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
      final int firstCookie = firstKeepAliveCookie();
      KeepAliveRtt.probeAndRecord(keepAlive, rttTracker, address, firstCookie);
      Thread.ofVirtual()
          .name("keepalive-" + address)
          // WS78: per-connection: an Error ends this connection.
          .uncaughtExceptionHandler(PeerThreadFailures.endsConnection("keepalive-client", mux))
          .start(
              () -> {
                int[] cookie = {firstCookie};
                KeepAliveRunner.runPeriodic(
                    KEEP_ALIVE_INTERVAL_MILLIS,
                    () -> true,
                    () -> {
                      cookie[0] = KeepAlive.nextCookie(cookie[0]); // HC14: random, never the last
                      // Probe + measure the RTT into the shared tracker; log it per peer (#49).
                      KeepAliveRtt.probeAndRecord(keepAlive, rttTracker, address, cookie[0]);
                      LOG.log(
                          System.Logger.Level.INFO,
                          KeepAliveRtt.logLine(
                              KeepAliveRtt.Direction.OUTBOUND, address, rttTracker));
                    },
                    mux::close);
              });
    } catch (Throwable failed) {
      if (reader != null && consumers != null) {
        consumers.unregister(peerId);
      }
      mux.close();
      throw failed;
    }
    return new Connection(mux, peerId, chainSync, blockFetch, consumers, reader);
  }
}
