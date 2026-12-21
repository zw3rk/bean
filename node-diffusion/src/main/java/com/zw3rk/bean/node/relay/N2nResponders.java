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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Responders;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchSendObservers;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchServer;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncServer;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveServer;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosServable;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.network.protocols.peersharing.PeerSharingServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxIngestActivity;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.IntFunction;

/**
 * The <b>responder (server) half</b> of the N2N mini-protocol bundle, started on a duplex {@link
 * Mux}: it serves our selected chain (ChainSync + BlockFetch over a {@link ChainReader}) so peers
 * can sync our chain — <em>this is how forged blocks diffuse</em> — answers KeepAlive, and consumes
 * the peer's transactions through a caller-supplied {@link TxConsumer}.
 *
 * <p>The keystone of N2N block diffusion (plan {@code lode/plan/n2n-multipeer-diffusion.md} Stage
 * 0): a Cardano connection is full-duplex — once it is "hot" the peer runs its <em>initiators</em>
 * (ChainSync/BlockFetch/TxSubmission2) against <em>our responders</em>. Running this bundle on an
 * <b>outbound</b> connection (the one we dialed) lets the upstream relay pull our chain over the
 * same TCP connection — so a producer behind NAT can diffuse forged blocks without any inbound
 * listener. The complementary initiator half (follow + push mempool) is the {@code …Client} set.
 * Each responder runs on its own virtual thread; they end when the mux closes (a disconnect closes
 * their channels).
 */
public final class N2nResponders {

  private N2nResponders() {}

  /**
   * Start the responder bundle on {@code mux}. {@code reader} serves our chain and {@code
   * txConsumer} (nullable) receives TxSubmission2 traffic — when null the transaction responder is
   * not started (chain diffusion only).
   */
  public static void start(Mux mux, ChainReader reader, TxConsumer txConsumer) {
    start(mux, reader, txConsumer, ProtocolViolationLog.shared(), null);
  }

  /** Start the responder bundle and advertise peers through the same provider-owned surface. */
  public static void start(
      Mux mux,
      ChainReader reader,
      TxConsumer txConsumer,
      IntFunction<List<PeerAddress>> advertisedPeers) {
    start(mux, reader, txConsumer);
    if (advertisedPeers != null) {
      Thread.ofVirtual()
          .name("serve-peer-sharing")
          .uncaughtExceptionHandler(
              PeerThreadFailures.endsConnectionOnError("peersharing-server", mux))
          .start(
              retiringOnExit(
                  mux.responderChannel(MiniProtocolId.PEER_SHARING),
                  restarting(
                      mux.responderChannel(MiniProtocolId.PEER_SHARING),
                      mux.peerLabel(),
                      "peer-sharing",
                      () ->
                          new PeerSharingServer(
                              mux.responderChannel(MiniProtocolId.PEER_SHARING),
                              advertisedPeers,
                              mux.peerLabel(),
                              ProtocolViolationLog.shared()))));
    }
  }

  /**
   * As {@link #start(Mux, ChainReader, TxConsumer, IntFunction)}, plus — when {@code leiosLayer} is
   * non-null — the Leios relay responders ({@link #startLeios}) on the SAME mux
   * (PLAN-RELAY-leios-carriage.md §2.1.C.ii: the relay's outbound bootstrap dial to the public
   * magic-164 hubs). {@code null} keeps every existing caller of the 4-arg overload byte-for-byte.
   *
   * @return a handle whose {@code close()} tears the Leios responders down (interrupt + bounded
   *     join); a no-op handle when {@code leiosLayer} is null.
   */
  public static AutoCloseable start(
      Mux mux,
      ChainReader reader,
      TxConsumer txConsumer,
      IntFunction<List<PeerAddress>> advertisedPeers,
      LeiosServable leiosLayer) {
    start(mux, reader, txConsumer, advertisedPeers);
    return leiosLayer == null ? () -> {} : startLeios(mux, leiosLayer, () -> true);
  }

  /** As above, speaking {@code wire}'s LeiosNotify and LeiosFetch. */
  public static AutoCloseable start(
      Mux mux,
      ChainReader reader,
      TxConsumer txConsumer,
      IntFunction<List<PeerAddress>> advertisedPeers,
      LeiosServable leiosLayer,
      WireGeneration wire) {
    start(mux, reader, txConsumer, advertisedPeers);
    return leiosLayer == null ? () -> {} : startLeios(mux, leiosLayer, () -> true, wire);
  }

  /**
   * Start ONLY the Leios relay responders — {@code DemoLeiosNotify} (mux 18) + {@code
   * DemoLeiosFetch} (mux 19) — on {@code mux}, served from {@code layer}. Used where the rest of
   * the responder bundle either already runs (the inbound accept path, {@link
   * com.zw3rk.bean.network.protocols.relay.RelayServer}) or is deliberately not wanted on this
   * link (the producer's authenticated backhaul, which serves votes only —
   * PLAN-RELAY-leios-carriage.md §2.1.A).
   *
   * <p>Task #26: a notify responder can park in {@code Source.next()} <b>off the mux</b> (e.g. a
   * {@code LeiosRelayStore} subscription blocked on its own log, or a {@code LeiosVoteBuffer}
   * subscription blocked on its own monitor) — {@code mux.close()} alone does not release it. The
   * returned handle's {@code close()} therefore interrupts BOTH responder threads before joining
   * them (bounded 1 s each), mirroring {@code RelayServer}'s inbound MUX-W2 discipline.
   * Interrupting the fetch responder too is harmless: it always blocks strictly on the mux channel,
   * which {@code mux.close()} already releases.
   */
  public static AutoCloseable startLeios(Mux mux, LeiosServable layer, BooleanSupplier running) {
    return startLeios(mux, layer, running, WireGeneration.W36);
  }

  /** As {@link #startLeios(Mux, LeiosServable, BooleanSupplier)}, speaking {@code wire}. */
  public static AutoCloseable startLeios(
      Mux mux, LeiosServable layer, BooleanSupplier running, WireGeneration wire) {
    return startLeios(mux, layer, running, wire, false);
  }

  /**
   * As above; with {@code replayOwn} (the producer's backhaul) the notify stream starts with a
   * replay of what this node originated and the previous session may have lost.
   */
  public static AutoCloseable startLeios(
      Mux mux,
      LeiosServable layer,
      BooleanSupplier running,
      WireGeneration wire,
      boolean replayOwn) {
    String peer = mux.peerLabel();
    ProtocolViolationLog violations = ProtocolViolationLog.shared();
    Thread fetch =
        Thread.ofVirtual()
            .name("serve-leios-fetch")
            .uncaughtExceptionHandler(
                PeerThreadFailures.endsConnectionOnError("leios-fetch-server", mux))
            .start(
                retiringOnExit(
                    mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                    () ->
                        new DemoLeiosFetchServer(
                                mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                                layer,
                                peer,
                                violations,
                                wire)
                            .serve(running)));
    Thread notify =
        Thread.ofVirtual()
            .name("serve-leios-notify")
            .uncaughtExceptionHandler(
                PeerThreadFailures.endsConnectionOnError("leios-notify-server", mux))
            .start(
                retiringOnExit(
                    mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                    () ->
                        new DemoLeiosNotifyServer(
                                mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                                layer.notificationSource(wire, replayOwn),
                                peer,
                                violations,
                                wire)
                            .serve(running)));
    return () -> {
      fetch.interrupt();
      notify.interrupt();
      joinQuietly(fetch);
      joinQuietly(notify);
    };
  }

  private static final long LEIOS_CLOSE_JOIN_MILLIS = 1_000;

  private static void joinQuietly(Thread t) {
    try {
      t.join(LEIOS_CLOSE_JOIN_MILLIS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /**
   * Wave P4 spawn point for the Peras ObjectDiffusion responders (PERAS_CERT 16 / PERAS_VOTE 17)
   * on {@code mux}: runs {@code perasStarter} <b>only</b> when the handshake on this connection
   * negotiated {@code perasSupport} ({@code mux.acceptedPerasSupport()}, i.e. local {@code
   * --peras} && remote support on a field-carrying version). With negotiation absent — the
   * default with {@code --peras} off — nothing is spawned and the bundle is byte-identical to
   * before Peras existed; an SDU on 16/17 in that state still tears the connection down at the
   * mux. The starter itself (node-app's {@code PerasDiffusionWiring}) owns the responder
   * threads and their teardown with the mux.
   *
   * @return {@code true} iff the starter ran
   */
  public static boolean startPeras(Mux mux, Runnable perasStarter) {
    java.util.Objects.requireNonNull(mux, "mux");
    java.util.Objects.requireNonNull(perasStarter, "perasStarter");
    if (!mux.acceptedPerasSupport()) {
      return false;
    }
    perasStarter.run();
    return true;
  }

  /** Start only the KeepAlive responder on an already-negotiated duplex session. */
  public static void startKeepAlive(Mux mux) {
    Thread.ofVirtual()
        .name("serve-keepalive")
        .uncaughtExceptionHandler(PeerThreadFailures.endsConnectionOnError("keepalive-server", mux))
        .start(
            retiringOnExit(
                mux.responderChannel(MiniProtocolId.KEEP_ALIVE),
                restarting(
                    mux.responderChannel(MiniProtocolId.KEEP_ALIVE),
                    mux.peerLabel(),
                    "keep-alive",
                    () ->
                        new KeepAliveServer(
                            mux.responderChannel(MiniProtocolId.KEEP_ALIVE),
                            mux.peerLabel(),
                            ProtocolViolationLog.shared()))));
  }

  /** Attribute a custom responder's malformed input without leaking the violation sink. */
  public static void endOnViolation(String peer, String protocol, RuntimeException violation) {
    Responders.endOnViolation(ProtocolViolationLog.shared(), peer, protocol, violation);
  }

  /**
   * Run an essential responder body and collapse the whole bearer when it ends (return OR throw) —
   * the dialled-duplex counterpart of RelayServer.startResponder's MUX-W2 teardown (AR4-07).
   * Without it a malformed message to a served essential protocol on an OUTBOUND link kills that
   * one responder while the bearer stays healthy, so our service to the peer dies with nothing
   * reconnecting.
   */
  private static Runnable collapsingOnExit(Mux mux, Runnable body) {
    return () -> {
      try {
        body.run();
      } finally {
        mux.close();
      }
    };
  }

  /**
   * HC58: run a NON-essential responder body and retire its channel when it ends (return OR throw):
   * the bearer stays up (BEAN-ADR-20260817-01), so without this the dead mini-protocol's channel
   * kept buffering whatever the peer still sent until its cap tore the whole bearer down.
   */
  /** HC58 follow-up: restart the responder after a clean end (see RelayServer#restarting). */
  private static Runnable restarting(
      MuxChannel channel,
      String peer,
      String protocol,
      java.util.function.Supplier<? extends Responders.Restartable> factory) {
    return () -> Responders.runRestartingOnCleanExit(channel, peer, protocol, factory);
  }

  private static Runnable retiringOnExit(MuxChannel channel, Runnable body) {
    return () -> {
      try {
        body.run();
      } finally {
        channel.retire();
      }
    };
  }

  /**
   * As above, attributing any peer protocol violation on this duplex connection to the mux's peer
   * label and routing it through {@code violations} (so an upstream relay that sends us something
   * out-of-protocol over the responder bundle is logged with its identity and counted).
   */
  private static void start(
      Mux mux, ChainReader reader, TxConsumer txConsumer, ProtocolViolationLog violations) {
    start(mux, reader, txConsumer, violations, null);
  }

  /**
   * Start the responder bundle plus, when {@code leiosStore} is non-null, the <b>Leios relay</b>
   * responders — {@code DemoLeiosNotify} (mux 18, offers/votes) + {@code DemoLeiosFetch} (mux 19,
   * EB bodies + txs) served from a {@link LeiosServable} — so a downstream peer that dials us can
   * fetch the Leios layer we followed (bean as a Leios relay; participation Level 1). Off (null)
   * for non-Leios links. Each responder runs on its own virtual thread and ends with the mux.
   */
  private static void start(
      Mux mux, ChainReader reader, TxConsumer txConsumer, LeiosServable leiosStore) {
    start(mux, reader, txConsumer, ProtocolViolationLog.shared(), leiosStore);
  }

  /**
   * The full responder bundle: serve the chain (ChainSync/BlockFetch) attributing any peer protocol
   * violation to {@code violations}, answer KeepAlive, consume the peer's txs through {@code
   * txConsumer} (when non-null), and — when {@code leiosStore} is non-null — also serve the Leios
   * relay layer (DemoLeiosNotify + DemoLeiosFetch). The narrower overloads delegate here.
   */
  private static void start(
      Mux mux,
      ChainReader reader,
      TxConsumer txConsumer,
      ProtocolViolationLog violations,
      LeiosServable leiosStore) {
    start(mux, reader, txConsumer, violations, leiosStore, WireGeneration.W36);
  }

  private static void start(
      Mux mux,
      ChainReader reader,
      TxConsumer txConsumer,
      ProtocolViolationLog violations,
      LeiosServable leiosStore,
      WireGeneration wire) {
    String peer = mux.peerLabel();
    // AR4-07: the ESSENTIAL protocols (ChainSync/BlockFetch) must collapse the whole bearer when
    // their responder ends — one malformed message otherwise kills our service to this peer while
    // the dialled duplex link stays up, silently and un-reconnecting. This mirrors the inbound
    // path's MUX-W2 (RelayServer.startResponder's finally{mux.close()}); mux.close() is idempotent
    // and unblocks every sibling responder parked in receive(), so the dial loop reconnects clean.
    // HC58 follow-up: a CLEAN end (the peer's MsgDone, e.g. it demoted us hot→warm) restarts the
    // responder instead, as upstream's inbound governor does; every other exit still collapses.
    MuxChannel chainSyncChannel = mux.responderChannel(MiniProtocolId.CHAIN_SYNC);
    // WS78: essential — any Throwable the responder does not handle ends the connection (the
    // collapse below) and is counted; the non-essential responders end it only on an Error.
    Thread.ofVirtual()
        .name("serve-chainsync")
        .uncaughtExceptionHandler(PeerThreadFailures.endsConnection("chainsync-server", mux))
        .start(
            collapsingOnExit(
                mux,
                restarting(
                    chainSyncChannel,
                    peer,
                    "chain-sync",
                    () -> new ChainSyncServer(chainSyncChannel, reader, peer, violations))));
    MuxChannel blockFetchChannel = mux.responderChannel(MiniProtocolId.BLOCK_FETCH);
    Thread.ofVirtual()
        .name("serve-blockfetch")
        .uncaughtExceptionHandler(PeerThreadFailures.endsConnection("blockfetch-server", mux))
        .start(
            collapsingOnExit(
                mux,
                () ->
                    new BlockFetchServer(
                            blockFetchChannel,
                            reader,
                            peer,
                            violations,
                            BlockFetchSendObservers.forPeer(peer))
                        .runRestartingOnCleanExit()));
    // Always answer the peer's KeepAlive probes so it does not drop us as dead.
    Thread.ofVirtual()
        .name("serve-keepalive")
        .uncaughtExceptionHandler(PeerThreadFailures.endsConnectionOnError("keepalive-server", mux))
        .start(
            retiringOnExit(
                mux.responderChannel(MiniProtocolId.KEEP_ALIVE),
                restarting(
                    mux.responderChannel(MiniProtocolId.KEEP_ALIVE),
                    mux.peerLabel(),
                    "keep-alive",
                    () ->
                        new KeepAliveServer(
                            mux.responderChannel(MiniProtocolId.KEEP_ALIVE), peer, violations))));
    if (txConsumer != null) {
      Thread.ofVirtual()
          .name("serve-txsub")
          .uncaughtExceptionHandler(PeerThreadFailures.endsConnectionOnError("txsub2-server", mux))
          .start(
              retiringOnExit(
                  mux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                  restarting(
                      mux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                      mux.peerLabel(),
                      "tx-submission2",
                      () ->
                          new TxSubmission2Server(
                              mux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                              txConsumer,
                              peer,
                              violations,
                              // BEAN-AR-20260818-17: onDead is the owner's decision point and this
                              // site left it unwired, so a conviction dropped an ingest source with
                              // nothing but a stderr line to show for it. Recorded rather than
                              // restarted: re-running a responder that was just judged dead is how
                              // a
                              // conviction loop starts, and the peer owns re-establishing its
                              // provider
                              // role.
                              TxIngestActivity.shared()::recordConviction))));
    }
    // Leios relay (participation Level 1): serve the followed Leios layer to downstream peers. The
    // Leios layer is best-effort and shares this bearer with block diffusion, so — like every
    // responder here — its thread ending must not tear the bearer down (nothing closes the mux on
    // exit). Pass the peer + violation sink so a malformed / out-of-protocol Leios message is
    // attributed and counted (Responders.endOnViolation inside serve) rather than dying as a bare
    // unchecked throw on a virtual thread with no uncaught-exception handler (F1).
    if (leiosStore != null) {
      Thread.ofVirtual()
          .name("serve-leios-fetch")
          .uncaughtExceptionHandler(
              PeerThreadFailures.endsConnectionOnError("leios-fetch-server", mux))
          .start(
              retiringOnExit(
                  mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                  () ->
                      new DemoLeiosFetchServer(
                              mux.responderChannel(DemoLeiosFetch.MINI_PROTOCOL_ID),
                              leiosStore,
                              peer,
                              violations,
                              wire)
                          .serve(() -> true)));
      Thread.ofVirtual()
          .name("serve-leios-notify")
          .uncaughtExceptionHandler(
              PeerThreadFailures.endsConnectionOnError("leios-notify-server", mux))
          .start(
              retiringOnExit(
                  mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                  () ->
                      new DemoLeiosNotifyServer(
                              mux.responderChannel(DemoLeiosNotify.MINI_PROTOCOL_ID),
                              leiosStore.notificationSource(wire),
                              peer,
                              violations,
                              wire)
                          .serve(() -> true)));
    }
  }
}
