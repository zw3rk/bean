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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.api.N2nResponderSession;
import com.zw3rk.bean.network.protocols.api.OutboundN2nCaptureTransport;
import com.zw3rk.bean.network.protocols.api.PeerDeliveryObserver;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.sentry.event.RawObject;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.event.SentryPayload.VerifyStatus;
import java.util.HexFormat;
import java.util.Optional;

/**
 * The owner-side capture core for provider-owned outbound connections. It accepts copied, lossless
 * capture events from {@link OutboundN2nCaptureTransport}, emits {@code block_header_seen} per
 * roll-forward and {@code peer_chain_rollback} per reorg, and fetches selected block bodies by
 * {@link BlockPolicy} (emitting {@code block_body_seen}).
 *
 * <p>The network provider exclusively owns muxes, mini-protocol clients, keepalive, reconnect, peer
 * discovery, and task lifetime. This class owns only sentry policy/state/publication and receives
 * copied facade values plus the provider's one-block fetch capability.
 */
final class CaptureFollow {

  /** Provider KeepAlive probe interval. */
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

  /** Deliver one lossless provider-owned event through the owner capture semantics. */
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
      case OutboundN2nCaptureTransport.CaptureEvent.TransactionId ignored ->
          throw new IllegalArgumentException("transaction announcements use CapturingTxConsumer");
      case OutboundN2nCaptureTransport.CaptureEvent.TransactionBody ignored ->
          throw new IllegalArgumentException("transaction bodies use CapturingTxConsumer");
    }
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

  /** Emit a rollback from copied provider-owned values. */
  private void emitRollback(
      N2nResponderSession.Point to, N2nResponderSession.Tip tip, PeerContext ctx) {
    sink.publish(
        new SentryPayload.ChainRollback(
            to.hash(), to.slot(), tip.point().hash(), tip.point().slot()),
        ctx);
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
}
