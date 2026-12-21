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

import com.zw3rk.bean.consensus.peras.PerasCertDiffusion;
import com.zw3rk.bean.consensus.peras.PerasCertStore;
import com.zw3rk.bean.consensus.peras.PerasMetrics;
import com.zw3rk.bean.consensus.peras.PerasObjectAdmission;
import com.zw3rk.bean.consensus.peras.PerasParams;
import com.zw3rk.bean.consensus.peras.PerasPeerRateLimiter;
import com.zw3rk.bean.consensus.peras.PerasVoteDiffusion;
import com.zw3rk.bean.consensus.peras.PerasVoteStore;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Wave P4 N2N wiring for Peras ObjectDiffusion (PERAS_CERT 16 / PERAS_VOTE 17): spawns the
 * inbound (initiator) and outbound (responder) drivers on a negotiated connection, and registers
 * the {@link PerasMetrics} Prometheus section.
 *
 * <p><b>Flag-off safety is structural:</b> both starters return {@code false} and spawn nothing
 * unless {@link Mux#acceptedPerasSupport()} — which itself requires the local {@code --peras}
 * offer AND the remote's support on a field-carrying version. With {@code --peras} off (the
 * default) no session is ever constructed, the handshake offers {@code perasSupport=false}, and
 * SDUs on 16/17 tear the connection down at the mux exactly as before this wave. Egress classes
 * are the mux's {@code EgressPriority} mapping (cert {@code PERAS_CERT}, vote {@code ELEVATED},
 * both strictly below HIGH ChainSync/KeepAlive).
 *
 * <p>Driver threads are virtual; a protocol violation inside a driver records the violation and
 * closes the mux itself (see the ObjectDiffusion drivers), so this wiring only supervises
 * thread exit and the peer gauges. The composition root ({@code BootConfigStage}) opens the
 * boot session via {@link #openSession} and installs it in the {@code PerasSessionRegistry}
 * when {@code --peras} is on; connection paths consult the registry. Epoch <em>contexts</em>
 * (committees per epoch) are still provisioned by the P5 producer wave — until then the
 * resolver resolves nothing and admission cleanly defers every object.
 */
public final class PerasDiffusionWiring {

  private PerasDiffusionWiring() {}

  /**
   * Live Peras muxes and their per-mux state (M-4 / NEW CRITICAL-1 / NEW HIGH-2): cert+vote x
   * initiator+responder share one record per mux, so a duplex connection counts as ONE active
   * peer and {@code peerDisconnected} fires only when every Peras driver on that mux has exited.
   * The record also makes a duplicate {@code startInitiator}/{@code startResponder} on the same
   * mux an atomic no-op (belt-and-suspenders against a caller that starts a direction twice,
   * e.g. {@code N2nDuplex.start} plus an explicit starter at the call site).
   */
  private static final Map<Mux, PeerState> ACTIVE_PEERS =
      Collections.synchronizedMap(new WeakHashMap<>());

  /** Per-mux Peras driver state; every field guarded by {@code synchronized (ACTIVE_PEERS)}. */
  private static final class PeerState {
    boolean initiatorStarted;
    boolean responderStarted;
    /** Exact number of drivers actually spawned and not yet exited (2 per direction). */
    int activeDrivers;
  }

  /** A live Peras diffusion session: the two stores plus the admission pipeline over them. */
  public record Session(
      PerasCertStore certStore, PerasVoteStore voteStore, PerasObjectAdmission admission) {
    public Session {
      Objects.requireNonNull(certStore, "certStore");
      Objects.requireNonNull(voteStore, "voteStore");
      Objects.requireNonNull(admission, "admission");
    }

    /** The metrics sink of the admission pipeline. */
    public PerasMetrics metrics() {
      return admission.metrics();
    }

    /**
     * Close the session (H-2): wake parked outbound awaiters via the vote-store close, close the
     * durable cert store (releasing its file lock), and clear the process-wide registry so no
     * later boot in this JVM inherits armed Peras state. Idempotent at the store level.
     */
    public void close() {
      voteStore.close();
      try {
        certStore.close();
      } catch (java.io.IOException closeFailure) {
        System.getLogger(PerasDiffusionWiring.class.getName())
            .log(System.Logger.Level.WARNING, "Peras cert store close failed", closeFailure);
      }
      com.zw3rk.bean.network.protocols.objectdiffusion.PerasSessionRegistry.clear();
    }
  }

  /**
   * Canonical rate-limit key for a mux (H-1): the remote host/IP with any ephemeral port and
   * direction prefix stripped, so reconnect churn from one host shares one bucket; an unknown
   * label ({@code "?"}) gets a unique per-connection identity so unrelated peers never collide.
   */
  static String canonicalPeerKey(String peerLabel, Mux mux) {
    String label = peerLabel == null ? "" : peerLabel.trim();
    for (String prefix : new String[] {"inbound:", "outbound:", "in ", "out "}) {
      if (label.startsWith(prefix)) {
        label = label.substring(prefix.length()).trim();
        break;
      }
    }
    int slash = label.lastIndexOf('/');
    if (slash >= 0) {
      label = label.substring(slash + 1);
    }
    // NEW LOW-3: strip a trailing :port only when it unambiguously IS a port — at most one
    // colon (IPv4/hostname), or a bracketed [ipv6]:port. A bare portless IPv6 address
    // (many colons, no brackets) must never be mangled by dropping its last hextet.
    if (label.startsWith("[") && label.endsWith("]")) {
      // bare bracketed IPv6 with no port: keep as-is
    } else if (label.startsWith("[") && label.contains("]:")) {
      int close = label.indexOf("]:");
      String tail = label.substring(close + 2);
      if (!tail.isEmpty() && tail.chars().allMatch(Character::isDigit)) {
        label = label.substring(0, close + 1);
      }
    } else if (label.chars().filter(c -> c == ':').count() <= 1) {
      int colon = label.lastIndexOf(':');
      if (colon > 0) {
        String tail = label.substring(colon + 1);
        if (!tail.isEmpty() && tail.chars().allMatch(Character::isDigit)) {
          label = label.substring(0, colon);
        }
      }
    }
    label = label.trim();
    if (label.isEmpty() || label.equals("?")) {
      return "mux-" + System.identityHashCode(mux);
    }
    return label;
  }

  /**
   * Atomically claim one direction (initiator or responder) on {@code mux} and reserve {@code
   * drivers} driver slots (exactly 2: cert + vote). Returns {@code true} iff the caller won the
   * claim and must spawn the drivers; a duplicate claim on the same mux+direction is a no-op
   * returning {@code false} (NEW CRITICAL-1). {@code true} is also returned iff this claim took
   * {@code activeDrivers} from 0 to positive — encoded by the caller checking the pre-claim
   * state via {@link Claim}.
   */
  private enum Claim { FIRST, SUBSEQUENT, DUPLICATE }

  private static Claim claimDirection(Mux mux, boolean responder, int drivers) {
    synchronized (ACTIVE_PEERS) {
      PeerState state = ACTIVE_PEERS.get(mux);
      if (state == null) {
        state = new PeerState();
        ACTIVE_PEERS.put(mux, state);
      }
      if (responder) {
        if (state.responderStarted) {
          return Claim.DUPLICATE;
        }
        state.responderStarted = true;
      } else {
        if (state.initiatorStarted) {
          return Claim.DUPLICATE;
        }
        state.initiatorStarted = true;
      }
      boolean first = state.activeDrivers == 0;
      state.activeDrivers += drivers;
      return first ? Claim.FIRST : Claim.SUBSEQUENT;
    }
  }

  /** Release one driver slot; {@code true} iff the last one went away (peerDisconnected). */
  private static boolean releasePeer(Mux mux) {
    synchronized (ACTIVE_PEERS) {
      PeerState state = ACTIVE_PEERS.get(mux);
      if (state == null) {
        return false;
      }
      state.activeDrivers--;
      if (state.activeDrivers <= 0) {
        ACTIVE_PEERS.remove(mux);
        return true;
      }
      return false;
    }
  }

  /** Test/diagnostic visibility: drivers currently registered on {@code mux} (0 if none). */
  static int activeDriverCount(Mux mux) {
    synchronized (ACTIVE_PEERS) {
      PeerState state = ACTIVE_PEERS.get(mux);
      return state == null ? 0 : state.activeDrivers;
    }
  }

  private static Runnable peerExit(Mux mux, Session session, String rateKey) {
    return () -> {
      if (releasePeer(mux)) {
        session.metrics().peerDisconnected();
        // H-1: only a refilled-to-full bucket may be dropped on disconnect (never reset an
        // attacker's depleted bucket); idle eviction in the limiter handles the rest.
        session.admission().rateLimiter().removePeerIfFull(rateKey);
      }
    };
  }

  /**
   * Start the responder (outbound) drivers for certs and votes on {@code mux}, iff Peras was
   * negotiated on this connection. Channels are acquired BEFORE the peer is registered (M-4),
   * so a channel failure can never leak a {@code peerConnected} count.
   *
   * @return {@code true} iff any driver was spawned
   */
  public static boolean startResponder(Mux mux, Session session) {
    Objects.requireNonNull(mux, "mux");
    Objects.requireNonNull(session, "session");
    if (!mux.acceptedPerasSupport()) {
      return false;
    }
    String rateKey = canonicalPeerKey(mux.peerLabel(), mux);
    MuxChannel certChannel;
    MuxChannel voteChannel;
    try {
      certChannel = mux.responderChannel(MiniProtocolId.PERAS_CERT);
      voteChannel = mux.responderChannel(MiniProtocolId.PERAS_VOTE);
    } catch (RuntimeException channelFailure) {
      System.getLogger(PerasDiffusionWiring.class.getName())
          .log(System.Logger.Level.WARNING, "Peras responder channel acquisition failed", channelFailure);
      return false;
    }
    // NEW CRITICAL-1/HIGH-2: atomically claim the responder direction and reserve exactly
    // 2 driver slots; a duplicate start on this mux is a no-op returning false.
    Claim claim = claimDirection(mux, true, 2);
    if (claim == Claim.DUPLICATE) {
      return false;
    }
    if (claim == Claim.FIRST) {
      session.metrics().peerConnected();
    }
    Runnable onExit = peerExit(mux, session, rateKey);
    spawn(
        "peras-cert-outbound",
        () ->
            PerasCertDiffusion.outbound(
                    certChannel, session.certStore(), rateKey, ProtocolViolationLog.shared())
                .run(),
        onExit);
    spawn(
        "peras-vote-outbound",
        () ->
            PerasVoteDiffusion.outbound(
                    voteChannel, session.voteStore(), rateKey, ProtocolViolationLog.shared())
                .run(),
        onExit);
    return true;
  }

  /**
   * Start the initiator (inbound) drivers for certs and votes on {@code mux}, iff Peras was
   * negotiated on this connection. {@code terminateRequested} is polled between pipeline steps
   * (the upstream control-message seam); {@code null} means run until the connection ends.
   * Channels are acquired before peer registration (M-4); admission is keyed by the canonical
   * host key (H-1).
   *
   * @return {@code true} iff any driver was spawned
   */
  public static boolean startInitiator(Mux mux, Session session, BooleanSupplier terminateRequested) {
    Objects.requireNonNull(mux, "mux");
    Objects.requireNonNull(session, "session");
    if (!mux.acceptedPerasSupport()) {
      return false;
    }
    String rateKey = canonicalPeerKey(mux.peerLabel(), mux);
    MuxChannel certChannel;
    MuxChannel voteChannel;
    try {
      certChannel = mux.channel(MiniProtocolId.PERAS_CERT);
      voteChannel = mux.channel(MiniProtocolId.PERAS_VOTE);
    } catch (RuntimeException channelFailure) {
      System.getLogger(PerasDiffusionWiring.class.getName())
          .log(System.Logger.Level.WARNING, "Peras initiator channel acquisition failed", channelFailure);
      return false;
    }
    Claim claim = claimDirection(mux, false, 2);
    if (claim == Claim.DUPLICATE) {
      return false;
    }
    if (claim == Claim.FIRST) {
      session.metrics().peerConnected();
    }
    Runnable onExit = peerExit(mux, session, rateKey);
    spawn(
        "peras-cert-inbound",
        () ->
            PerasCertDiffusion.inbound(
                    certChannel,
                    session.certStore(),
                    session.admission(),
                    rateKey,
                    ProtocolViolationLog.shared(),
                    terminateRequested)
                .run(),
        onExit);
    spawn(
        "peras-vote-inbound",
        () ->
            PerasVoteDiffusion.inbound(
                    voteChannel,
                    session.voteStore(),
                    session.admission(),
                    rateKey,
                    ProtocolViolationLog.shared(),
                    terminateRequested)
                .run(),
        onExit);
    return true;
  }

  /**
   * Open the boot session under {@code dir} (created as needed): the durable cert store, the
   * vote store, and the admission pipeline over them with the production verifiers. The vote
   * store's context resolver delegates to {@code resolver}; its current round starts at zero
   * and is advanced by the P5 voter/forger wiring (which also provisions epoch contexts and
   * the chain-relative arrival clock — admission's arrival supplier is 0 until then, and with
   * no contexts resolved every object defers cleanly rather than verifying against nothing).
   */
  public static Session openSession(
      java.nio.file.Path dir, com.zw3rk.bean.consensus.peras.PerasEpochContextResolver resolver)
      throws java.io.IOException {
    return openSession(dir, resolver, PerasParams.DEFAULT_CONSENSUS);
  }

  /**
   * As {@link #openSession(java.nio.file.Path, PerasEpochContextResolver)} with explicit {@code
   * params} (H-2: the boot wires {@link PerasParams} from the Dijkstra genesis when present,
   * falling back to {@link PerasParams#DEFAULT_CONSENSUS} only when absent).
   */
  public static Session openSession(
      java.nio.file.Path dir,
      com.zw3rk.bean.consensus.peras.PerasEpochContextResolver resolver,
      PerasParams params)
      throws java.io.IOException {
    java.util.Objects.requireNonNull(dir, "dir");
    java.util.Objects.requireNonNull(resolver, "resolver");
    java.util.Objects.requireNonNull(params, "params");
    PerasCertStore certStore = PerasCertStore.open(dir, params);
    PerasVoteStore voteStore =
        new PerasVoteStore(
            round -> resolver.resolve(round).resolvedContext().filter(ctx -> ctx.contains(round)),
            512,
            10_000,
            1_000_000,
            com.zw3rk.bean.consensus.peras.PerasRoundNo.ZERO);
    PerasObjectAdmission admission =
        new PerasObjectAdmission(
            certStore,
            voteStore,
            resolver,
            PerasObjectAdmission.certVerifier(params),
            PerasObjectAdmission.voteVerifier(),
            new PerasMetrics(),
            voteStore::currentRound,
            voteStore::minAdmissibleRound,
            () -> 0L,
            new PerasPeerRateLimiter(32, 8),
            null);
    return new Session(certStore, voteStore, admission);
  }

  /** As {@link #openSession(java.nio.file.Path, com.zw3rk.bean.consensus.peras.PerasEpochContextResolver)}
   * with an empty resolver (resolves nothing until P5 provisions epoch contexts). */
  public static Session openSession(java.nio.file.Path dir) throws java.io.IOException {
    return openSession(dir, new com.zw3rk.bean.consensus.peras.PerasEpochContextResolver());
  }

  /**
   * Arm a boot session process-wide: install it in the {@code PerasSessionRegistry} (local
   * offer + gated starters) and register its metrics section. Returns the metrics registration,
   * which the boot carries on its config and closes on shutdown (H-2). Called only on a {@code
   * --peras} boot — flag-off boots install nothing and behave exactly as before.
   */
  public static MetricsSections.Registration armBootSession(Session session) {
    java.util.Objects.requireNonNull(session, "session");
    com.zw3rk.bean.network.protocols.objectdiffusion.PerasSessionRegistry.install(
        true,
        mux -> startResponder(mux, session),
        mux -> startInitiator(mux, session, null));
    return registerMetrics(session.metrics());
  }

  /** Register {@code metrics} as the shared {@code /metrics} "peras" section (close unregisters). */
  public static MetricsSections.Registration registerMetrics(PerasMetrics metrics) {
    Objects.requireNonNull(metrics, "metrics");
    return MetricsSections.shared().register("peras", metrics::prometheus);
  }

  private static void spawn(String name, Runnable body, Runnable onExit) {
    Thread.ofVirtual()
        .name(name)
        .start(
            () -> {
              try {
                body.run();
              } catch (RuntimeException driverFailure) {
                // The drivers record their own violation and close the mux before throwing;
                // supervision here only keeps the failure visible, never fatal to the node.
                System.getLogger(PerasDiffusionWiring.class.getName())
                    .log(System.Logger.Level.WARNING, "[" + name + "] driver ended: " + driverFailure);
              } finally {
                if (onExit != null) {
                  onExit.run();
                }
              }
            });
  }
}
