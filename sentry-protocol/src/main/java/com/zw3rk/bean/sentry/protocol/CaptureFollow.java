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
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.api.N2nResponderSession;
import com.zw3rk.bean.network.protocols.api.OutboundN2nCaptureTransport;
import com.zw3rk.bean.network.protocols.api.PeerDeliveryObserver;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.event.SentryPayload.VerifyStatus;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * The shared per-connection capture core: follow a peer's chain from its live tip, emitting {@code
 * block_header_seen} per roll-forward and {@code peer_chain_rollback} per reorg, and fetching
 * selected block bodies by {@link BlockPolicy} (emitting {@code block_body_seen}); plus the
 * periodic KeepAlive prober that tears the link down on probe failure. We follow from the
 * <em>tip</em> (not origin) — a sentry measures live propagation, not history, and holds no chain
 * to replay.
 *
 * <p>Both capture stacks delegate here so the capture semantics live <b>exactly once</b> (REUSE-2 /
 * SENTRY-6 in {@code lode/reports/2026-07-13-node-relay-sentry-deep-review.md}; previously ~120-180
 * lines were verbatim-duplicated, so every capture-semantics change — e.g. the #173 Dijkstra header
 * fields, the SENTRY-9 tolerant decode — had to land twice or the fleet forked on the {@code
 * peerselection} toggle):
 *
 * <ul>
 *   <li>the legacy {@link SentryFollower} owns its own connect/reconnect loop and calls {@link
 *       #followChain} on its foreground thread;
 *   <li>the provider-backed {@link PeerSelectionOutbound} receives copied capture events and calls
 *       {@link #deliver} without borrowing the provider's mux, protocol clients, or mutable
 *       governor.
 * </ul>
 *
 * <p>This holds only the capture dependencies shared by both stacks (network tag for keys, the
 * event sink, the bounded seen-state, the policy config, and the optional GLOBAL_DEDUP body
 * coordinator). The genuinely per-stack differences are passed in per call, not baked in: the
 * per-connection {@link Mux}, {@link PeerContext} and {@code running} predicate; the {@code
 * onRollForward} hook (the legacy stack passes a no-op); and the KeepAlive {@code
 * probeImmediately}/{@code onClose} wiring. The provider-backed stack owns those lifecycle concerns
 * and gives this class only copied facade values.
 */
final class CaptureFollow {

  /** KeepAlive cookie ("SEntry") and probe interval — shared by both capture stacks. */
  static final int KEEP_ALIVE_COOKIE = 0x5E0;

  static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;

  private final Network network;
  private final SentryEventSink sink;
  private final CaptureState state;
  private final CaptureConfig config;

  // GLOBAL_DEDUP: route fetched bodies to the coordinator (claim → direct-R2 PUT) instead of the
  // ingest spool. Null on the default (spool-to-ingest) path.
  private final BodyCaptureCoordinator bodyCoordinator;

  CaptureFollow(
      Network network,
      SentryEventSink sink,
      CaptureState state,
      CaptureConfig config,
      BodyCaptureCoordinator bodyCoordinator) {
    this.network = network;
    this.sink = sink;
    this.state = state;
    this.config = config;
    this.bodyCoordinator = bodyCoordinator;
  }

  /**
   * Follow {@code mux}'s peer forward from its current tip, emitting {@code block_header_seen} per
   * roll-forward and {@code peer_chain_rollback} per reorg, and fetching selected block bodies per
   * the {@link BlockPolicy}. {@code onRollForward} fires once per ChainSync RollForward message —
   * before the header is decoded — so the caller can mark upstream delivery (peer-selection
   * metrics) or do nothing (the legacy follower passes a no-op). Runs on the caller's thread; a
   * disconnect throws out of here into the caller's reconnect/close path, and {@code running} going
   * false ends the loop cleanly.
   */
  void followChain(Mux mux, PeerContext ctx, BooleanSupplier running, Runnable onRollForward) {
    ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
    BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));

    Point start = peerTip(chainSync).point();
    if (!(chainSync.findIntersect(List.of(start)) instanceof ChainSyncMessage.IntersectFound)) {
      start = peerTip(chainSync).point(); // tip advanced between calls — re-anchor
      chainSync.findIntersect(List.of(start));
    }
    boolean positioned = false; // the first reply is the cursor RollBackward to our start point
    while (running.getAsBoolean()) {
      ChainSyncMessage update = chainSync.requestNext();
      if (update instanceof ChainSyncMessage.RollForward forward) {
        positioned = true;
        onRollForward.run(); // upstreamyness hook: this peer just fed us a fresh header (or no-op)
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
        emitHeaderSeen(header, ctx);
        if (config.blockPolicy().fetchBody(header.headerHash(), state.seenBlocks())) {
          fetchAndEmitBody(blockFetch, header, ctx);
        }
      } else if (update instanceof ChainSyncMessage.RollBackward rollback) {
        if (positioned) {
          emitRollback(rollback, ctx); // a real reorg
        } else {
          positioned = true; // initial cursor positioning at our start point, not a reorg
        }
      } else if (update instanceof ChainSyncMessage.Done) {
        return; // the peer terminated ChainSync cleanly — the caller reconnects
      }
    }
  }

  /**
   * Deliver one lossless provider-owned capture event through the same owner event semantics as
   * {@link #followChain}. The provider retains every mux/protocol task and supplies only copied
   * values plus a one-block fetch capability.
   */
  void deliver(
      OutboundN2nCaptureTransport.CaptureEvent event,
      PeerContext ctx,
      OutboundN2nCaptureTransport transport,
      PeerDeliveryObserver observer) {
    switch (event) {
      case OutboundN2nCaptureTransport.CaptureEvent.RollForward forward -> {
        // Preserve the old upstreamyness signal: any fresh, provider-validated roll-forward marks
        // the peer served before owner decoding/publishing.
        observer.observe(new PeerDeliveryObserver.Delivery(forward.peer(), 0, forward.at()));
        Optional<BlockHeader> decoded = BlockHeader.tryDecode(forward.rawHeaderCbor());
        if (decoded.isEmpty() || !decoded.get().isParsed()) {
          return;
        }
        BlockHeader header = decoded.get();
        emitHeaderSeen(header, ctx);
        if (config.blockPolicy().fetchBody(header.headerHash(), state.seenBlocks())) {
          fetchAndEmitBody(transport, forward.peer(), forward.point(), header, ctx);
        }
      }
      case OutboundN2nCaptureTransport.CaptureEvent.Rollback rollback ->
          emitRollback(rollback.point(), rollback.tip(), ctx);
    }
  }

  /** The peer's current tip (via a findIntersect at origin, which always reports the tip). */
  static Tip peerTip(ChainSyncClient chainSync) {
    ChainSyncMessage atOrigin = chainSync.findIntersect(List.of(Point.ORIGIN));
    if (atOrigin instanceof ChainSyncMessage.IntersectFound found) {
      return found.tip();
    }
    if (atOrigin instanceof ChainSyncMessage.IntersectNotFound notFound) {
      return notFound.tip();
    }
    throw new ProtocolException("expected an intersect reply, got " + atOrigin);
  }

  private void emitHeaderSeen(BlockHeader header, PeerContext ctx) {
    // Goal #1: feed every followed header into the shared best-seen-tip holder, so
    // BestSeenTipReader can advertise a real network-liveness tip over ChainSync instead of the
    // hardcoded Tip(ORIGIN, 0) an EmptyChainReader answers with. Monotone by blockNo (see
    // CaptureState#observeTip) — a peer rollback or a shorter fork from a different peer never
    // regresses it.
    state.observeTip(new Tip(Point.at(header.slot(), header.headerHash()), header.blockNo()));

    // Task #69: surface protocol_major and protocol_minor from the Praos
    // header_body[9]=[major,minor].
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

  private void emitRollback(ChainSyncMessage.RollBackward rollback, PeerContext ctx) {
    Point to = rollback.point();
    sink.publish(
        new SentryPayload.ChainRollback(
            to.hash(), to.slotNo(), rollback.tip().point().hash(), rollback.tip().point().slotNo()),
        ctx);
  }

  /** Emit a rollback from copied provider-owned values. */
  private void emitRollback(
      N2nResponderSession.Point to, N2nResponderSession.Tip tip, PeerContext ctx) {
    sink.publish(
        new SentryPayload.ChainRollback(
            to.hash(), to.slot(), tip.point().hash(), tip.point().slot()),
        ctx);
  }

  /** Fetch a single block body and emit {@code block_body_seen} (edge body-hash verified). */
  private void fetchAndEmitBody(BlockFetchClient blockFetch, BlockHeader header, PeerContext ctx) {
    try {
      Point point = Point.at(header.slot(), header.headerHash());
      List<byte[]> blocks = blockFetch.fetchRange(point, point);
      if (blocks.isEmpty()) {
        return;
      }
      emitBody(blocks.getFirst(), header, ctx);
    } catch (RuntimeException captureFailed) {
      // Best-effort body capture: a fetch error must not abort the header follow.
    }
  }

  /** Fetch a single block through the provider capability and emit it through the owner sink. */
  private void fetchAndEmitBody(
      OutboundN2nCaptureTransport transport,
      PeerDeliveryObserver.Peer peer,
      N2nResponderSession.Point point,
      BlockHeader header,
      PeerContext ctx) {
    try {
      transport.fetchBlock(peer, point).ifPresent(raw -> emitBody(raw, header, ctx));
    } catch (RuntimeException captureFailed) {
      // Best-effort body capture: a fetch error must not reject the lossless header delivery.
    }
  }

  /** Verify, store, and publish one fetched block body independent of its transport. */
  private void emitBody(byte[] raw, BlockHeader header, PeerContext ctx) {
    VerifyStatus bodyHashOk = VerifyStatus.UNKNOWN;
    try {
      BlockView view = BlockView.decode(raw);
      // ACCEPT-EITHER (#199): verify-and-FLAG under verbatim OR definite-rewrite framing so the
      // sentry does not false-flag the indefinite-committed half of the mixed magic-164 chain.
      bodyHashOk =
          view.bodyHashMatches(view.header().bodyHash()) ? VerifyStatus.OK : VerifyStatus.MISMATCH;
    } catch (RuntimeException undecodable) {
      bodyHashOk = VerifyStatus.MISMATCH; // captured anyway; central decodes the raw bytes
    }
    byte[] sha = Sha256.of(raw);
    String ref;
    if (bodyCoordinator != null) {
      // GLOBAL_DEDUP: route the block body to the coordinator (claim → direct-R2 PUT), keyed by
      // the block hash, so each block is stored once fleet-wide.
      bodyCoordinator.submit(network.tag(), RawObject.Kind.BLOCK, header.headerHash(), raw);
      ref = "raw/" + network.tag() + "/block/" + HexFormat.of().formatHex(header.headerHash());
    } else {
      ref = sink.publishRawObject(new RawObject(RawObject.Kind.BLOCK, sha, raw));
    }
    // txCount is left 0 at the edge — extracting the block's tx ids needs the ledger decoder,
    // which the lightweight edge does not link; the central enricher fills it from the raw bytes.
    sink.publish(
        new SentryPayload.BlockBodySeen(
            header.headerHash(), sha, header.slot(), header.blockNo(), 0, ref, bodyHashOk),
        ctx);
  }

  /**
   * Periodically probe the peer over KeepAlive so the relay keeps us hot, tearing the link down on
   * a probe failure. {@code probeImmediately} controls whether the first probe precedes the sleep;
   * {@code onClose} tears the legacy connection down. Provider-backed outbound owns its keepalive
   * lifecycle behind the network facade.
   */
  void periodicKeepAlive(
      KeepAliveClient keepAlive,
      boolean probeImmediately,
      BooleanSupplier running,
      Runnable onClose) {
    SentryKeepAliveLoop.run(
        KEEP_ALIVE_COOKIE,
        probeImmediately,
        KEEP_ALIVE_INTERVAL_MILLIS,
        running,
        keepAlive::probe,
        onClose);
  }
}
