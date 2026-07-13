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
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.peerselection.MutablePeerMetrics;
import com.zw3rk.bean.network.protocols.peerselection.PeerConnection;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import com.zw3rk.bean.sentry.event.SentryPayload;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A peer-selection {@link PeerConnection} that <b>captures</b> instead of following: {@link
 * #activate()} attaches the block-capture follow (ChainSync from the live tip → {@code
 * block_header_seen}, BlockFetch by policy → {@code block_body_seen}) plus the serve-minimal
 * responders and a self-advertising {@link PeerSharingServer}; {@link #sharePeers(int)} runs the
 * PeerSharing client for discovery. This is the framework-driven form of {@code
 * SentryFollower.followChain} — the connect/reconnect loop and the governor are the {@code
 * PeerSelectionLoop}'s job now.
 *
 * <p><b>No outbound tx-capture.</b> Over an <em>outbound</em> connection the peer is the acceptor,
 * so it never runs its tx-submission provider toward us (the dialer-pushes direction) — that
 * responder always received nothing. The mempool is captured by {@link SentryInbound} (peers
 * dialing us); the outbound path is pure block + discovery
 * (lode/plan/sentry-outbound-on-peerselection.md).
 *
 * <p><b>Lifecycle.</b> {@code activate} starts the capture threads (and returns promptly — they run
 * until torn down); {@code deactivate} signals them to stop (soft — the threads also exit when the
 * mux closes); {@code close} tears the mux down (hard — every blocked protocol read unblocks). Once
 * a capture thread sees the connection drop it self-closes, and {@link #isAlive()} then reports
 * {@code false} so the {@code PeerSelectionLoop} reaps its established/active slot.
 */
final class CapturePeerConnection implements PeerConnection {

  private final PeerAddress peer;
  private final Mux mux;
  private final PeerContext ctx;
  private final Network network;
  private final SentryEventSink sink;
  private final CaptureState state;
  private final CaptureConfig config;
  private final KnownSet knownSet; // nullable — GLOBAL_DEDUP only
  private final BodyCaptureCoordinator bodyCoordinator; // nullable — GLOBAL_DEDUP only
  private final List<PeerAddress> advertisedSelf;
  private final int negotiatedPeerSharing;
  private final MutablePeerMetrics metrics; // nullable — feeds the loop's delivery (upstreamyness)
  private final ChainReader emptyReader = new EmptyChainReader();

  // The shared capture core (REUSE-2): the chain-follow / header+body capture / keepalive prober is
  // identical to the legacy SentryFollower, so both delegate to CaptureFollow. knownSet is retained
  // for constructor symmetry but is not used by the chain follow, so it stays out of the core.
  private final CaptureFollow capture;

  private final AtomicBoolean running = new AtomicBoolean(false);
  private final AtomicBoolean closed =
      new AtomicBoolean(false); // dropped/torn down (≠ deactivated)

  CapturePeerConnection(
      PeerAddress peer,
      Mux mux,
      PeerContext ctx,
      Network network,
      SentryEventSink sink,
      CaptureState state,
      CaptureConfig config,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator,
      List<PeerAddress> advertisedSelf,
      int negotiatedPeerSharing,
      MutablePeerMetrics metrics) {
    this.peer = peer;
    this.mux = mux;
    this.ctx = ctx;
    this.network = network;
    this.sink = sink;
    this.state = state;
    this.config = config;
    this.knownSet = knownSet;
    this.bodyCoordinator = bodyCoordinator;
    this.advertisedSelf = List.copyOf(advertisedSelf);
    this.negotiatedPeerSharing = negotiatedPeerSharing;
    this.metrics = metrics;
    this.capture = new CaptureFollow(network, sink, state, config, bodyCoordinator);
  }

  @Override
  public PeerAddress peer() {
    return peer;
  }

  /** Warm → hot: attach the capture follow + serve-minimal responders. Returns once started. */
  @Override
  public void activate() {
    if (!running.compareAndSet(false, true)) {
      return; // already active (idempotent)
    }
    // Serve-minimal: answer the peer's chain/keepalive initiators over an empty chain so it does
    // not
    // tear us down; self-advertise over PeerSharing when negotiated.
    startThread(
        "sentry-serve-chainsync",
        new ChainSyncServer(mux.responderChannel(MiniProtocolId.CHAIN_SYNC), emptyReader)::run);
    startThread(
        "sentry-serve-blockfetch",
        new BlockFetchServer(mux.responderChannel(MiniProtocolId.BLOCK_FETCH), emptyReader)::run);
    startThread(
        "sentry-serve-keepalive",
        new KeepAliveServer(mux.responderChannel(MiniProtocolId.KEEP_ALIVE))::run);
    if (negotiatedPeerSharing >= Handshake.PEER_SHARING_ENABLED) {
      startThread(
          "sentry-serve-peershare",
          new PeerSharingServer(
                  mux.responderChannel(MiniProtocolId.PEER_SHARING), amount -> advertisedSelf)
              ::run);
    }
    // KeepAlive client on its own thread (probe immediately then periodically) — so activate()
    // returns promptly and the capture follow starts without waiting on a round-trip. probeImmediately
    // = true here (no separate eager probe as in SentryFollower); onClose is our lifecycle close().
    startThread(
        "sentry-keepalive",
        () ->
            capture.periodicKeepAlive(
                new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)),
                /* probeImmediately= */ true,
                running::get,
                this::close));
    // The capture follow itself (header + selected bodies) — self-closes on a drop. The roll-forward
    // hook marks upstream delivery on the loop's shared metrics (upstreamyness signal).
    startThread(
        "sentry-capture-follow",
        () -> {
          try {
            capture.followChain(
                mux,
                ctx,
                running::get,
                () -> {
                  if (metrics != null) {
                    metrics.markServed(peer); // this peer just fed us a fresh header
                  }
                });
          } finally {
            if (running.get()) {
              close(); // the peer dropped (not a deactivate) — free the slot
            }
          }
        });
  }

  /** Hot → warm: signal the capture threads to stop (they also exit when the mux closes). */
  @Override
  public void deactivate() {
    running.set(false);
  }

  @Override
  public List<PeerAddress> sharePeers(int amount) {
    if (negotiatedPeerSharing < Handshake.PEER_SHARING_ENABLED) {
      // The peer did NOT negotiate PeerSharing — sending it a protocol-10 request is unexpected and
      // many relays RST the whole connection in response (the root cause of the ~30s peer resets).
      return List.of();
    }
    try {
      List<PeerAddress> shared =
          new PeerSharingClient(mux.channel(MiniProtocolId.PEER_SHARING)).requestPeers(amount);
      sink.publish(
          new SentryPayload.PeerEvent(
              "peer_sharing", "outbound", String.valueOf(shared.size()), 0, 0, ""),
          ctx);
      return shared;
    } catch (RuntimeException dropped) {
      return List.of(); // best-effort discovery; a failed share is not fatal
    }
  }

  @Override
  public void close() {
    running.set(false);
    closed.set(true);
    mux.close();
  }

  /**
   * False once dropped/closed — so the {@code PeerSelectionLoop} reaps us. {@link #deactivate()}
   * (hot→warm) keeps the connection alive (the mux stays open), so it does <em>not</em> flip this.
   */
  @Override
  public boolean isAlive() {
    return !closed.get();
  }

  /** Only ask peers that negotiated PeerSharing — others RST us on an unexpected request. */
  @Override
  public boolean isPeerSharingCapable() {
    return negotiatedPeerSharing >= Handshake.PEER_SHARING_ENABLED;
  }

  private void startThread(String name, Runnable body) {
    Thread.ofVirtual()
        .name(name + "-" + peer)
        .start(
            () -> {
              try {
                body.run();
              } catch (RuntimeException dropped) {
                // the connection dropped — the follow's finally (or close) tears it down
              }
            });
  }
}
