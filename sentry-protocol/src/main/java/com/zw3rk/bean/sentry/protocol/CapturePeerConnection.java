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
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.peerselection.MutablePeerMetrics;
import com.zw3rk.bean.network.protocols.peerselection.PeerConnection;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.event.SentryPayload.VerifyStatus;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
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

  private static final int KEEP_ALIVE_COOKIE = 0x5E0; // "SEntry"
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;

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
    // returns promptly and the capture follow starts without waiting on a round-trip.
    startThread(
        "sentry-keepalive",
        () -> periodicKeepAlive(new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE))));
    // The capture follow itself (header + selected bodies) — self-closes on a drop.
    startThread(
        "sentry-capture-follow",
        () -> {
          try {
            followChain();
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

  // ---- capture (lifted from SentryFollower) -----------------------------------------------

  private void followChain() {
    ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
    BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));

    Point start = peerTip(chainSync).point();
    if (!(chainSync.findIntersect(List.of(start)) instanceof ChainSyncMessage.IntersectFound)) {
      start = peerTip(chainSync).point(); // tip advanced between calls — re-anchor
      chainSync.findIntersect(List.of(start));
    }
    boolean positioned = false; // the first reply is the cursor RollBackward to our start point
    while (running.get()) {
      ChainSyncMessage update = chainSync.requestNext();
      if (update instanceof ChainSyncMessage.RollForward forward) {
        positioned = true;
        if (metrics != null) {
          metrics.markServed(peer); // upstreamyness: this peer just fed us a fresh header
        }
        // SENTRY-9: tolerate a malformed header like the tx path — skip it, don't throw out of the
        // follow loop and tear down the connection (a full reconnect per bad header).
        Optional<BlockHeader> decoded = BlockHeader.tryDecode(forward.header());
        if (decoded.isEmpty()) {
          continue; // undecodable header CBOR — skip, stay connected
        }
        BlockHeader header = decoded.get();
        if (!header.isParsed()) {
          continue; // an un-parsed era (Byron near origin, etc.) — Conway AND Dijkstra are current
        }
        emitHeaderSeen(header);
        if (config.blockPolicy().fetchBody(header.headerHash(), state.seenBlocks())) {
          fetchAndEmitBody(blockFetch, header);
        }
      } else if (update instanceof ChainSyncMessage.RollBackward rollback) {
        if (positioned) {
          emitRollback(rollback); // a real reorg
        } else {
          positioned = true; // initial cursor positioning at our start point, not a reorg
        }
      } else if (update instanceof ChainSyncMessage.Done) {
        return; // the peer terminated ChainSync cleanly
      }
    }
  }

  private static Tip peerTip(ChainSyncClient chainSync) {
    ChainSyncMessage atOrigin = chainSync.findIntersect(List.of(Point.ORIGIN));
    if (atOrigin instanceof ChainSyncMessage.IntersectFound found) {
      return found.tip();
    }
    if (atOrigin instanceof ChainSyncMessage.IntersectNotFound notFound) {
      return notFound.tip();
    }
    throw new ProtocolException("expected an intersect reply, got " + atOrigin);
  }

  private void emitHeaderSeen(BlockHeader header) {
    // Task #69: surface protocol_major and protocol_minor from the Praos header_body[9]=[major,minor].
    // The minor is a node-implementation fingerprint: 0=cardano-node, 67=bean, 69=dingo (see
    // consensus/BlockForge.java BEAN_PROTOCOL_MINOR). Both values come directly from the decoded
    // header, so no extra I/O or network call is required.
    sink.publish(
        new SentryPayload.BlockHeaderSeen(
            header.headerHash(),
            header.prevHash(),
            header.slot(),
            header.blockNo(),
            header.bodyHash(),
            header.issuerVkeyHash(),
            header.bodySize(),
            (int) header.protocolMajor(),
            (int) header.protocolMinor()),
        ctx);
  }

  private void emitRollback(ChainSyncMessage.RollBackward rollback) {
    Point to = rollback.point();
    sink.publish(
        new SentryPayload.ChainRollback(
            to.hash(), to.slotNo(), rollback.tip().point().hash(), rollback.tip().point().slotNo()),
        ctx);
  }

  /** Fetch a single block body and emit {@code block_body_seen} (edge body-hash verified). */
  private void fetchAndEmitBody(BlockFetchClient blockFetch, BlockHeader header) {
    try {
      Point point = Point.at(header.slot(), header.headerHash());
      List<byte[]> blocks = blockFetch.fetchRange(point, point);
      if (blocks.isEmpty()) {
        return;
      }
      byte[] raw = blocks.get(0);
      VerifyStatus bodyHashOk = VerifyStatus.UNKNOWN;
      try {
        BlockView view = BlockView.decode(raw);
        bodyHashOk =
            Arrays.equals(view.computedBodyHash(), view.header().bodyHash())
                ? VerifyStatus.OK
                : VerifyStatus.MISMATCH;
      } catch (RuntimeException undecodable) {
        bodyHashOk = VerifyStatus.MISMATCH; // captured anyway; central decodes the raw bytes
      }
      byte[] sha = Sha256.of(raw);
      String ref;
      if (bodyCoordinator != null) {
        bodyCoordinator.submit(network.tag(), RawObject.Kind.BLOCK, header.headerHash(), raw);
        ref = "raw/" + network.tag() + "/block/" + HexFormat.of().formatHex(header.headerHash());
      } else {
        ref = sink.publishRawObject(new RawObject(RawObject.Kind.BLOCK, sha, raw));
      }
      sink.publish(
          new SentryPayload.BlockBodySeen(
              header.headerHash(), sha, header.slot(), header.blockNo(), 0, ref, bodyHashOk),
          ctx);
    } catch (RuntimeException captureFailed) {
      // Best-effort body capture: a fetch error must not abort the header follow.
    }
  }

  private void periodicKeepAlive(KeepAliveClient keepAlive) {
    SentryKeepAliveLoop.run(
        KEEP_ALIVE_COOKIE,
        /* probeImmediately= */ true,
        KEEP_ALIVE_INTERVAL_MILLIS,
        running::get,
        keepAlive::probe,
        this::close);
  }
}
