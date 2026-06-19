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

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.util.function.BooleanSupplier;

/**
 * The per-connection capture loop for one peer: dial, negotiate the N2N handshake declaring <b>
 * InitiatorAndResponder</b> (so the peer pushes us its mempool, the whole point — design §3.3),
 * keep the link alive, run the capture mini-protocols, and reconnect on a drop. Mirrors the trimmed
 * shape of {@code node-app NodeFollower}, but observes instead of storing/validating: no chain DB,
 * no ledger.
 *
 * <p>This S1 form connects, handshakes, and keeps alive; S2/S3/S4 add the tx/header/block capture
 * inside {@link #runConnection} at the marked insertion point.
 */
public final class SentryFollower {

  private static final int KEEP_ALIVE_COOKIE = 0x5E0; // "SEntry"
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;

  private final Network network;
  private final SentryEventSink sink;
  private final byte[] hmacSecret;
  private final String hmacKeyId;
  private final SentryConnector connector;
  private final SeenCache seenTx;
  private final CaptureConfig config;
  private final ChainReader emptyReader = new EmptyChainReader();

  public SentryFollower(
      Network network,
      SentryEventSink sink,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryConnector connector,
      SeenCache seenTx,
      CaptureConfig config) {
    this.network = network;
    this.sink = sink;
    this.hmacSecret = hmacSecret.clone();
    this.hmacKeyId = hmacKeyId;
    this.connector = connector;
    this.seenTx = seenTx;
    this.config = config;
  }

  /** Follow {@code peer} until {@code running} goes false, reconnecting after each drop. */
  public void follow(PeerAddress peer, BooleanSupplier running) {
    while (running.getAsBoolean()) {
      PeerContext ctx =
          PeerContext.forPeer(peer.host(), peer.port(), network.magic(), hmacSecret, hmacKeyId);
      try (Mux mux = connector.connect(peer)) {
        // DIFF-1 equivalent: initiatorOnly=false so the peer runs its tx-submission initiator
        // against our consumer — the only way a capture node receives diffusing transactions.
        HandshakeResult hs =
            HandshakeClient.negotiate(
                mux.channel(MiniProtocolId.HANDSHAKE), network.magic(), /* initiatorOnly= */ false);
        if (!(hs instanceof HandshakeResult.Accepted accepted)) {
          sink.publish(peerEvent("peer_handshake_refused", "", String.valueOf(hs)), ctx);
          throw new ProtocolException("handshake refused by " + peer + ": " + hs);
        }
        sink.publish(
            peerEvent("peer_handshake_complete", String.valueOf(accepted.version()), ""), ctx);
        runConnection(mux, ctx, running);
      } catch (RuntimeException disconnect) {
        if (!running.getAsBoolean()) {
          return; // graceful stop
        }
        sink.publish(peerEvent("peer_disconnected", "", summarize(disconnect)), ctx);
        sleep(config.reconnectBackoffMillis());
      }
    }
  }

  /**
   * Drive one live connection until it drops or {@code running} goes false. The <b>serve-minimal</b>
   * responder bundle keeps the link healthy and captures the peer's transactions:
   *
   * <ul>
   *   <li>{@link CapturingTxConsumer} on the TxSubmission2 responder — the tx capture (§3.1);
   *   <li>ChainSync + BlockFetch responders over an {@link EmptyChainReader} — answer the peer's
   *       initiators correctly so it does not tear us down (§3.2);
   *   <li>a KeepAlive responder, and our own KeepAlive probe so the peer keeps us hot.
   * </ul>
   *
   * <p>Notably <b>absent</b>: any TxSubmission2 <em>initiator</em>/provider — the sentry never
   * offers, serves, or re-submits transactions (non-propagation, §4.3). S3/S4 add the ChainSync
   * follow initiator + BlockFetch capture.
   */
  private void runConnection(Mux mux, PeerContext ctx, BooleanSupplier running) {
    // Tx capture: pull the peer's transactions into observations (never a mempool).
    Thread.ofVirtual()
        .name("sentry-capture-tx")
        .start(
            new TxSubmission2Server(
                    mux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                    new CapturingTxConsumer(
                        sink, ctx, config.capturePolicy(), seenTx, config.computeTxId()))
                ::run);
    // Serve-minimal: answer the peer's chain initiators over an empty chain (no teardown).
    Thread.ofVirtual()
        .name("sentry-serve-chainsync")
        .start(
            new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), emptyReader)::run);
    Thread.ofVirtual()
        .name("sentry-serve-blockfetch")
        .start(
            new BlockFetchServer(mux.responderChannel(MiniProtocolId.BLOCK_FETCH), emptyReader)
                ::run);
    Thread.ofVirtual()
        .name("sentry-serve-keepalive")
        .start(new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);

    KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
    keepAlive.probe(KEEP_ALIVE_COOKIE); // initial liveness handshake

    // ── S3/S4 capture insertion point: ChainSync follow (header capture) + BlockFetch bodies ──

    periodicKeepAlive(keepAlive, running); // blocks until the connection drops or we stop
  }

  private void periodicKeepAlive(KeepAliveClient keepAlive, BooleanSupplier running) {
    int cookie = KEEP_ALIVE_COOKIE;
    try {
      while (running.getAsBoolean()) {
        Thread.sleep(KEEP_ALIVE_INTERVAL_MILLIS);
        cookie = (cookie + 1) & 0xFFFF;
        keepAlive.probe(cookie);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    // A RuntimeException (channel closed on disconnect) propagates to follow()'s catch → reconnect.
  }

  private SentryPayload.PeerEvent peerEvent(String kind, String version, String closeReason) {
    return new SentryPayload.PeerEvent(kind, "outbound", version, 0, 0, closeReason);
  }

  private static String summarize(RuntimeException e) {
    String msg = e.getMessage();
    return e.getClass().getSimpleName() + (msg != null ? ": " + msg : "");
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
