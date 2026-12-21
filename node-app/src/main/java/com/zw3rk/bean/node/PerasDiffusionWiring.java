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
  }

  /**
   * Start the responder (outbound) drivers for certs and votes on {@code mux}, iff Peras was
   * negotiated on this connection.
   *
   * @return {@code true} iff any driver was spawned
   */
  public static boolean startResponder(Mux mux, Session session) {
    Objects.requireNonNull(mux, "mux");
    Objects.requireNonNull(session, "session");
    if (!mux.acceptedPerasSupport()) {
      return false;
    }
    String peer = mux.peerLabel();
    session.metrics().peerConnected();
    spawn(
        "peras-cert-outbound",
        () ->
            PerasCertDiffusion.outbound(
                    mux.responderChannel(MiniProtocolId.PERAS_CERT),
                    session.certStore(),
                    peer,
                    ProtocolViolationLog.shared())
                .run(),
        () -> session.metrics().peerDisconnected());
    spawn(
        "peras-vote-outbound",
        () ->
            PerasVoteDiffusion.outbound(
                    mux.responderChannel(MiniProtocolId.PERAS_VOTE),
                    session.voteStore(),
                    peer,
                    ProtocolViolationLog.shared())
                .run(),
        null);
    return true;
  }

  /**
   * Start the initiator (inbound) drivers for certs and votes on {@code mux}, iff Peras was
   * negotiated on this connection. {@code terminateRequested} is polled between pipeline steps
   * (the upstream control-message seam); {@code null} means run until the connection ends.
   *
   * @return {@code true} iff any driver was spawned
   */
  public static boolean startInitiator(Mux mux, Session session, BooleanSupplier terminateRequested) {
    Objects.requireNonNull(mux, "mux");
    Objects.requireNonNull(session, "session");
    if (!mux.acceptedPerasSupport()) {
      return false;
    }
    String peer = mux.peerLabel();
    session.metrics().peerConnected();
    spawn(
        "peras-cert-inbound",
        () ->
            PerasCertDiffusion.inbound(
                    mux.channel(MiniProtocolId.PERAS_CERT),
                    session.certStore(),
                    session.admission(),
                    peer,
                    ProtocolViolationLog.shared(),
                    terminateRequested)
                .run(),
        () -> session.metrics().peerDisconnected());
    spawn(
        "peras-vote-inbound",
        () ->
            PerasVoteDiffusion.inbound(
                    mux.channel(MiniProtocolId.PERAS_VOTE),
                    session.voteStore(),
                    session.admission(),
                    peer,
                    ProtocolViolationLog.shared(),
                    terminateRequested)
                .run(),
        null);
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
    java.util.Objects.requireNonNull(dir, "dir");
    java.util.Objects.requireNonNull(resolver, "resolver");
    PerasCertStore certStore = PerasCertStore.open(dir, PerasParams.DEFAULT_CONSENSUS);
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
            PerasObjectAdmission.certVerifier(PerasParams.DEFAULT_CONSENSUS),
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
   * offer + gated starters) and register its metrics section. Returns the metrics registration;
   * a boot keeps it for the process lifetime (deliberately never closed). Called only on a
   * {@code --peras} boot — flag-off boots install nothing and behave exactly as before.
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
