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
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingClient;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import com.zw3rk.bean.sentry.event.SentryPayload;
import com.zw3rk.bean.sentry.event.SentryPayload.VerifyStatus;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.function.BooleanSupplier;

/**
 * The per-connection capture loop for one peer: dial, negotiate the N2N handshake declaring <b>
 * InitiatorAndResponder</b> (so the peer pushes us its mempool, the whole point — design §3.3),
 * keep the link alive, run the capture mini-protocols, and reconnect on a drop. Mirrors the trimmed
 * shape of {@code node-app NodeFollower}, but observes instead of storing/validating: no chain DB,
 * no ledger.
 *
 * <p>Captures three planes: a peer's transactions (TxSubmission2 consumer — §3.1), its block
 * headers (ChainSync follow from the live tip — §5.7), and selected block bodies (BlockFetch by
 * policy — §5.8). The only state kept is the bounded {@link CaptureState} seenpools.
 */
public final class SentryFollower {

  private static final int KEEP_ALIVE_COOKIE = 0x5E0; // "SEntry"
  private static final long KEEP_ALIVE_INTERVAL_MILLIS = 20_000;

  // R3: abandon a peer after this many CONSECUTIVE connect/handshake failures (reset on a
  // successful
  // handshake) so the governor can rotate in a fresh PeerSharing-discovered peer — a
  // permanently-dead
  // seed must not hold a follow slot forever.
  private static final int MAX_CONSECUTIVE_FAILURES = 5;

  private final Network network;
  private final SentryEventSink sink;
  private final byte[] hmacSecret;
  private final String hmacKeyId;
  private final SentryConnector connector;
  private final CaptureState state;
  private final CaptureConfig config;
  private final PeerSink peerSink;
  private final ChainReader emptyReader = new EmptyChainReader();

  // GLOBAL_DEDUP wiring — null on the default (spool-to-ingest) path.
  private final KnownSet knownSet;
  private final BodyCaptureCoordinator bodyCoordinator;

  // Self-advertisement: the addresses we answer PeerSharing requests with (our own public inbound
  // endpoint), so peers learn to dial us and push their mempool. Empty ⇒ we share nothing (the
  // historical behaviour). Best-effort discovery; the reliable path is a pool-relay registration.
  private final java.util.List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress>
      advertisedSelf;

  // Workstream B (geo/ASN enrichment): an offline, in-process resolver run at dial — the raw host
  // is
  // still in-memory there for the HMAC — and the sensor's own coarse region. Both are privacy-safe
  // (ASN + org + 2-letter country only; never the raw host). Default = no enrichment.
  private final GeoResolver geoResolver;
  private final String sensorRegion;

  public SentryFollower(
      Network network,
      SentryEventSink sink,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryConnector connector,
      CaptureState state,
      CaptureConfig config) {
    this(network, sink, hmacSecret, hmacKeyId, connector, state, config, PeerSink.NONE);
  }

  /** As above, with a {@link PeerSink} for P2P peer discovery (PeerSharing). */
  public SentryFollower(
      Network network,
      SentryEventSink sink,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryConnector connector,
      CaptureState state,
      CaptureConfig config,
      PeerSink peerSink) {
    this(network, sink, hmacSecret, hmacKeyId, connector, state, config, peerSink, null, null);
  }

  /**
   * As above, with the GLOBAL_DEDUP collaborators: {@code knownSet} (bloom pre-filter) drives the
   * body-fetch decision and {@code bodyCoordinator} (claim → direct-R2 PUT) receives fetched bodies
   * instead of the ingest spool. Pass nulls for the default behaviour.
   */
  public SentryFollower(
      Network network,
      SentryEventSink sink,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryConnector connector,
      CaptureState state,
      CaptureConfig config,
      PeerSink peerSink,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator) {
    this(
        network,
        sink,
        hmacSecret,
        hmacKeyId,
        connector,
        state,
        config,
        peerSink,
        knownSet,
        bodyCoordinator,
        java.util.List.of());
  }

  /**
   * As above, plus {@code advertisedSelf} — the addresses we answer PeerSharing requests with (our
   * own public inbound endpoint), so peers discover and dial us to push their mempool. Empty ⇒ we
   * share nothing.
   */
  public SentryFollower(
      Network network,
      SentryEventSink sink,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryConnector connector,
      CaptureState state,
      CaptureConfig config,
      PeerSink peerSink,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator,
      java.util.List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress>
          advertisedSelf) {
    this(
        network,
        sink,
        hmacSecret,
        hmacKeyId,
        connector,
        state,
        config,
        peerSink,
        knownSet,
        bodyCoordinator,
        advertisedSelf,
        GeoResolver.NONE,
        "");
  }

  /**
   * As above, plus the Workstream B geo enrichment: an offline {@link GeoResolver} (run at dial,
   * where the raw host is still in-memory) and the sensor's own coarse {@code sensorRegion}. Both
   * ride onto the {@code peer_handshake_complete} event as privacy-safe labels (ASN + org + country
   * + region) — never the raw host. Pass {@link GeoResolver#NONE} + {@code ""} for no enrichment.
   */
  public SentryFollower(
      Network network,
      SentryEventSink sink,
      byte[] hmacSecret,
      String hmacKeyId,
      SentryConnector connector,
      CaptureState state,
      CaptureConfig config,
      PeerSink peerSink,
      KnownSet knownSet,
      BodyCaptureCoordinator bodyCoordinator,
      java.util.List<com.zw3rk.bean.network.protocols.peersharing.PeerAddress> advertisedSelf,
      GeoResolver geoResolver,
      String sensorRegion) {
    this.network = network;
    this.sink = sink;
    this.hmacSecret = hmacSecret.clone();
    this.hmacKeyId = hmacKeyId;
    this.connector = connector;
    this.state = state;
    this.config = config;
    this.peerSink = peerSink;
    this.knownSet = knownSet;
    this.bodyCoordinator = bodyCoordinator;
    this.advertisedSelf = java.util.List.copyOf(advertisedSelf);
    this.geoResolver = geoResolver == null ? GeoResolver.NONE : geoResolver;
    this.sensorRegion = sensorRegion == null ? "" : sensorRegion;
  }

  /**
   * Follow {@code peer} until {@code running} goes false, reconnecting after each drop — but give
   * up (return) after {@link #MAX_CONSECUTIVE_FAILURES} consecutive connect/handshake failures so
   * the agent's governor can rotate in a fresh peer (R3). A successful handshake resets the
   * counter.
   */
  public void follow(PeerAddress peer, BooleanSupplier running) {
    int consecutiveFailures = 0;
    while (running.getAsBoolean() && consecutiveFailures < MAX_CONSECUTIVE_FAILURES) {
      // Resolve the coarse geo/ASN label here, where the raw host is still in-memory (it is also
      // used to compute the HMAC), and carry it on the context (Workstream B). It only travels on
      // the peer_handshake_complete event below; the raw host is discarded after this.
      PeerContext ctx =
          PeerContext.forPeer(
              network.tag(),
              peer.host(),
              peer.port(),
              network.magic(),
              hmacSecret,
              hmacKeyId,
              geoResolver,
              sensorRegion);
      try (Mux mux = connector.connect(peer)) {
        // DIFF-1 equivalent: initiatorOnly=false so the peer runs its tx-submission initiator
        // against our consumer — the only way a capture node receives diffusing transactions. We
        // also advertise PeerSharing so the peer shares addresses (P2P sentry-peer discovery,
        // §6.1).
        HandshakeResult hs =
            HandshakeClient.negotiate(
                mux.channel(MiniProtocolId.HANDSHAKE),
                network.magic(),
                Handshake.MIN_VERSION,
                HandshakeClient.MAX_VERSION,
                /* initiatorOnly= */ false,
                config.peerSharing()
                    ? Handshake.PEER_SHARING_ENABLED
                    : Handshake.PEER_SHARING_DISABLED);
        if (!(hs instanceof HandshakeResult.Accepted accepted)) {
          sink.publish(peerEvent("peer_handshake_refused", "", String.valueOf(hs)), ctx);
          throw new ProtocolException("handshake refused by " + peer + ": " + hs);
        }
        consecutiveFailures = 0; // a live, handshaking peer — reset the give-up counter
        // Diagnostic: record whether the peer negotiated PeerSharing — if "disabled", this relay
        // will never hand us peers, so the follow set can't grow past the seeds.
        String peerSharing =
            accepted.data().peerSharing() >= Handshake.PEER_SHARING_ENABLED
                ? "peer-sharing=enabled"
                : "peer-sharing=disabled";
        // The one event that carries the coarse geo/ASN labels (resolved at dial above) + the
        // sensor's own region — once per connection, on handshake completion (Workstream B §B.2).
        sink.publish(
            new SentryPayload.PeerEvent(
                "peer_handshake_complete",
                "outbound",
                String.valueOf(accepted.version()),
                0,
                0,
                peerSharing,
                ctx.geo().asn(),
                ctx.geo().asnOrg(),
                ctx.geo().countryCode(),
                ctx.sensorRegion()),
            ctx);
        runConnection(mux, ctx, running, accepted.data().peerSharing());
      } catch (RuntimeException disconnect) {
        if (!running.getAsBoolean()) {
          return; // graceful stop
        }
        consecutiveFailures++;
        sink.publish(peerEvent("peer_disconnected", "", summarize(disconnect)), ctx);
        if (consecutiveFailures < MAX_CONSECUTIVE_FAILURES) {
          sleep(config.reconnectBackoffMillis());
        }
      }
    }
    if (running.getAsBoolean()) {
      // Abandoned a dead peer — the governor frees the slot and substitutes a discovered one.
      sink.publish(
          peerEvent("peer_abandoned", "", MAX_CONSECUTIVE_FAILURES + " consecutive failures"),
          PeerContext.forPeer(
              network.tag(), peer.host(), peer.port(), network.magic(), hmacSecret, hmacKeyId));
    }
  }

  /**
   * Drive one live connection until it drops or {@code running} goes false. The
   * <b>serve-minimal</b> responder bundle keeps the link healthy and captures the peer's
   * transactions:
   *
   * <ul>
   *   <li>{@link CapturingTxConsumer} on the TxSubmission2 responder — the tx capture (§3.1);
   *   <li>ChainSync + BlockFetch responders over an {@link EmptyChainReader} — answer the peer's
   *       initiators correctly so it does not tear us down (§3.2);
   *   <li>a KeepAlive responder, and our own KeepAlive probe so the peer keeps us hot.
   * </ul>
   *
   * <p>Notably <b>absent</b>: any TxSubmission2 <em>initiator</em>/provider — the sentry never
   * offers, serves, or re-submits transactions (non-propagation, §4.3). The foreground activity is
   * the ChainSync follow (header capture); KeepAlive probing runs on a side thread.
   */
  private void runConnection(
      Mux mux, PeerContext ctx, BooleanSupplier running, int negotiatedPeerSharing) {
    // Tx capture: pull the peer's transactions into observations (never a mempool).
    Thread.ofVirtual()
        .name("sentry-capture-tx")
        .start(
            new TxSubmission2Server(
                    mux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                    new CapturingTxConsumer(
                        sink,
                        ctx,
                        config.capturePolicy(),
                        state.seenTx(),
                        config.computeTxId(),
                        network.tag(),
                        knownSet,
                        bodyCoordinator))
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

    // P2P peer discovery: only when PeerSharing was negotiated on BOTH sides. We answer the peer's
    // address requests with our own public inbound endpoint ({@code advertisedSelf}) — so it learns
    // to dial us and push its mempool — or an empty list when we advertise nothing; meanwhile our
    // initiator asks it for more sentry-peers (fed to the PeerSink).
    if (config.peerSharing() && negotiatedPeerSharing >= Handshake.PEER_SHARING_ENABLED) {
      Thread.ofVirtual()
          .name("sentry-serve-peershare")
          .start(
              new PeerSharingServer(
                      mux.responderChannel(MiniProtocolId.PEER_SHARING), amount -> advertisedSelf)
                  ::run);
      Thread.ofVirtual().name("sentry-peershare").start(() -> peerShareLoop(mux, ctx, running));
    }

    // KeepAlive: an initial probe, then periodic probes on a side thread so the foreground can run
    // the ChainSync follow (the relay drops us if its KeepAlive timer expires even while we
    // follow).
    KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
    keepAlive.probe(KEEP_ALIVE_COOKIE);
    Thread.ofVirtual()
        .name("sentry-keepalive")
        .start(() -> periodicKeepAlive(mux, keepAlive, running));

    // Header + block capture: follow the peer's chain from its live tip (no chain DB).
    followChain(mux, ctx, running); // blocks until the connection drops or we stop
  }

  /**
   * Periodically ask the connected peer for more sentry-peer addresses over PeerSharing and feed
   * them to the {@link PeerSink} (the agent's pool). Runs on a side thread for the connection's
   * lifetime; a drop or stop ends it.
   */
  private void peerShareLoop(Mux mux, PeerContext ctx, BooleanSupplier running) {
    PeerSharingClient client = new PeerSharingClient(mux.channel(MiniProtocolId.PEER_SHARING));
    try {
      while (running.getAsBoolean()) {
        var shared = client.requestPeers(config.peerShareAmount());
        // Diagnostic: how many addresses this peer shared this round (0 ⇒ it shares nothing).
        sink.publish(peerEvent("peer_sharing", String.valueOf(shared.size()), ""), ctx);
        if (!shared.isEmpty()) {
          peerSink.discovered(PeerAddresses.fromShared(shared));
        }
        Thread.sleep(config.peerShareIntervalMillis());
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    } catch (RuntimeException dropped) {
      // PeerSharing channel closed on a disconnect — the follow loop handles reconnect.
    }
  }

  /**
   * Follow {@code mux}'s peer forward from its current tip, emitting {@code block_header_seen} per
   * roll-forward and {@code peer_chain_rollback} per reorg, and fetching selected block bodies per
   * the {@link BlockPolicy}. We follow from the <em>tip</em> (not origin) — a sentry measures live
   * propagation, not history, and holds no chain to replay. Runs on the connection's foreground
   * thread; a disconnect throws out of here into {@link #follow}'s reconnect.
   */
  private void followChain(Mux mux, PeerContext ctx, BooleanSupplier running) {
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
        return; // the peer terminated ChainSync cleanly — reconnect
      }
    }
  }

  /** The peer's current tip (via a findIntersect at origin, which always reports the tip). */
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

  private void emitHeaderSeen(BlockHeader header, PeerContext ctx) {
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

  private void emitRollback(ChainSyncMessage.RollBackward rollback, PeerContext ctx) {
    Point to = rollback.point();
    sink.publish(
        new SentryPayload.ChainRollback(
            to.hash(), to.slotNo(), rollback.tip().point().hash(), rollback.tip().point().slotNo()),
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
        // GLOBAL_DEDUP: route the block body to the coordinator (claim → direct-R2 PUT), keyed by
        // the block hash, so each block is stored once fleet-wide.
        bodyCoordinator.submit(
            network.tag(),
            com.zw3rk.bean.sentry.event.RawObject.Kind.BLOCK,
            header.headerHash(),
            raw);
        ref = "raw/" + network.tag() + "/block/" + HexFormat.of().formatHex(header.headerHash());
      } else {
        ref =
            sink.publishRawObject(
                new com.zw3rk.bean.sentry.event.RawObject(
                    com.zw3rk.bean.sentry.event.RawObject.Kind.BLOCK, sha, raw));
      }
      // txCount is left 0 at the edge — extracting the block's tx ids needs the ledger decoder,
      // which the lightweight edge does not link; the central enricher fills it from the raw bytes.
      sink.publish(
          new SentryPayload.BlockBodySeen(
              header.headerHash(), sha, header.slot(), header.blockNo(), 0, ref, bodyHashOk),
          ctx);
    } catch (RuntimeException captureFailed) {
      // Best-effort body capture: a fetch error must not abort the header follow.
    }
  }

  private void periodicKeepAlive(Mux mux, KeepAliveClient keepAlive, BooleanSupplier running) {
    SentryKeepAliveLoop.run(
        KEEP_ALIVE_COOKIE,
        /* probeImmediately= */ false,
        KEEP_ALIVE_INTERVAL_MILLIS,
        running,
        keepAlive::probe,
        mux::close);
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
