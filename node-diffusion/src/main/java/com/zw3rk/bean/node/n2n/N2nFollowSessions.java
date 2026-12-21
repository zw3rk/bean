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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.objectdiffusion.PerasSessionRegistry;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import com.zw3rk.bean.network.protocols.relay.DiffusionTimeouts;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Mux-backed constructors for the neutral N2N follow surface. */
public final class N2nFollowSessions {

  static final boolean HANDSHAKE_INITIATOR_ONLY = true;
  static final int HANDSHAKE_PEER_SHARING = 0;
  static final Set<Integer> ALLOWED_PROTOCOLS =
      Set.of(
          MiniProtocolId.HANDSHAKE.number(),
          MiniProtocolId.CHAIN_SYNC.number(),
          MiniProtocolId.BLOCK_FETCH.number(),
          MiniProtocolId.KEEP_ALIVE.number());

  private static final int CONNECT_TIMEOUT_MILLIS = DiffusionTimeouts.CONNECT_TIMEOUT_MILLIS;
  private static final int READ_TIMEOUT_MILLIS = 60_000;
  private static final int KEEP_ALIVE_COOKIE = 0x1234;

  private N2nFollowSessions() {}

  /**
   * Connect as a pure N2N initiator, negotiate ChainSync + BlockFetch, and keep the bearer live.
   *
   * <p>This factory deliberately advertises {@code initiatorOnly=true}: it does not start a
   * responder or tx-diffusion bundle. Active full-node duplex connections remain in the retained
   * node follower.
   */
  public static N2nFollowSessionFactory initiatorOnly(long networkMagic) {
    return configured(
        new Settings(
            networkMagic, CONNECT_TIMEOUT_MILLIS, READ_TIMEOUT_MILLIS, KEEP_ALIVE_COOKIE, true),
        null,
        () -> true);
  }

  /**
   * Configured pure-initiator session, optionally forwarding transactions on the same bearer.
   *
   * <p>The returned factory owns dial, handshake, KeepAlive, optional TxSubmission2, and close.
   * Callers retain only the owner-neutral {@link N2nFollowSession} operations.
   */
  public static N2nFollowSessionFactory configured(
      Settings settings, TxProvider txForward, BooleanSupplier running) {
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(running, "running");
    return endpoint -> connectInitiator(endpoint, settings, txForward, running);
  }

  /** Dial and liveness settings for a pure-initiator follow session. */
  public record Settings(
      long networkMagic,
      int connectTimeoutMillis,
      int readTimeoutMillis,
      int keepAliveCookie,
      boolean initialKeepAliveProbe) {
    public Settings {
      if (networkMagic < 0 || networkMagic > 0xFFFF_FFFFL) {
        throw new IllegalArgumentException("networkMagic must be an unsigned word32");
      }
      if (connectTimeoutMillis < 1) {
        throw new IllegalArgumentException("connectTimeoutMillis must be positive");
      }
      if (readTimeoutMillis < 0) {
        throw new IllegalArgumentException("readTimeoutMillis must not be negative");
      }
    }
  }

  private static N2nFollowSession connectInitiator(
      PeerEndpoint endpoint, Settings settings, TxProvider txForward, BooleanSupplier running) {
    Objects.requireNonNull(endpoint, "endpoint");
    Mux mux =
        Mux.connectTcp(
            endpoint.host(),
            endpoint.port(),
            settings.connectTimeoutMillis(),
            settings.readTimeoutMillis(),
            protocolsFor(txForward));
    HandshakeResult handshake;
    try {
      handshake =
          HandshakeClient.negotiate(
              mux.channel(MiniProtocolId.HANDSHAKE),
              settings.networkMagic(),
              HANDSHAKE_INITIATOR_ONLY,
              HANDSHAKE_PEER_SHARING,
              PerasSessionRegistry.localPerasSupport());
    } catch (RuntimeException failed) {
      mux.close();
      throw failed;
    }
    if (!(handshake instanceof HandshakeResult.Accepted)) {
      mux.close();
      throw new ProtocolException("handshake refused by " + endpoint + ": " + handshake);
    }

    // Wave P4: pull Peras certs/votes from this peer iff negotiated + a boot session exists.
    PerasSessionRegistry.startInitiator(mux);
    ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
    BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
    KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
    AtomicBoolean open = new AtomicBoolean(true);
    try {
      if (settings.initialKeepAliveProbe()) {
        keepAlive.probe(settings.keepAliveCookie());
      }
    } catch (RuntimeException failed) {
      open.set(false);
      mux.close();
      throw failed;
    }
    // WS78: both helpers are per-connection — an Error ends this session's bearer and is counted.
    Thread.ofVirtual()
        .name("n2n-follow-keepalive-" + endpoint)
        .uncaughtExceptionHandler(PeerThreadFailures.endsConnection("n2n-follow-keepalive", mux))
        .start(
            () ->
                KeepAliveRunner.runPeriodic(
                    keepAlive,
                    settings.keepAliveCookie(),
                    KeepAliveRunner.DEFAULT_INTERVAL_MILLIS,
                    () -> open.get() && running.getAsBoolean(),
                    mux::close));
    if (txForward != null) {
      Thread.ofVirtual()
          .name("n2n-follow-tx-forward-" + endpoint)
          .uncaughtExceptionHandler(PeerThreadFailures.endsConnection("n2n-follow-tx-forward", mux))
          .start(
              () -> {
                try {
                  new TxSubmission2Client(mux.channel(MiniProtocolId.TX_SUBMISSION2), txForward)
                      .run();
                } catch (RuntimeException ended) {
                  // A provider throw escapes TxSubmission2Client without closing the mux, so
                  // report it like every other connection failure (counted, logged, closed)
                  // instead of leaving tx forwarding silently dead on a live session.
                  PeerThreadFailures.connectionFailed(
                      "n2n-follow-tx-forward", mux.peerLabel(), ended, mux);
                  open.set(false);
                }
              });
    }

    return new N2nFollowSession() {
      @Override
      public ChainSyncMessage findIntersect(List<Point> points) {
        return chainSync.findIntersect(points);
      }

      @Override
      public void sendRequestNext() {
        chainSync.sendRequestNext();
      }

      @Override
      public ChainSyncMessage receiveNext() {
        return chainSync.receiveNext();
      }

      @Override
      public ChainSyncMessage receiveNext(long timeoutNanos) {
        return chainSync.receiveNext(timeoutNanos);
      }

      @Override
      public boolean awaitingReply() {
        return chainSync.awaitingReply();
      }

      @Override
      public List<byte[]> fetchRange(Point from, Point to) {
        return blockFetch.fetchRange(from, to);
      }

      @Override
      public List<byte[]> fetchRange(Point from, Point to, long maxBlocks) {
        return blockFetch.fetchRange(from, to, maxBlocks);
      }

      @Override
      public void close() {
        if (open.compareAndSet(true, false)) {
          mux.close();
        }
      }
    };
  }

  private static Set<Integer> protocolsFor(TxProvider txForward) {
    java.util.Set<Integer> base;
    if (txForward == null) {
      base = new java.util.HashSet<>(ALLOWED_PROTOCOLS);
    } else {
      base =
          new java.util.HashSet<>(
              Set.of(
                  MiniProtocolId.HANDSHAKE.number(),
                  MiniProtocolId.CHAIN_SYNC.number(),
                  MiniProtocolId.BLOCK_FETCH.number(),
                  MiniProtocolId.KEEP_ALIVE.number(),
                  MiniProtocolId.TX_SUBMISSION2.number()));
    }
    if (PerasSessionRegistry.localPerasSupport()) {
      // C-2 path 2: admit 16/17 when Peras is locally armed (gate still fails closed).
      base.add(MiniProtocolId.PERAS_CERT.number());
      base.add(MiniProtocolId.PERAS_VOTE.number());
    }
    return Set.copyOf(base);
  }
}
