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
package com.zw3rk.bean.network.protocols.objectdiffusion;

import com.zw3rk.bean.network.mux.Mux;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * Wave P4 production wiring seam: the composition root (node-app boot) installs the local Peras
 * offer and the per-connection responder/initiator starters here; connection paths
 * (handshake defaults, {@code RelayServer} inbound accept, the N2N responder bundles, the follow
 * sessions) consult it. This mirrors the existing {@code MetricsSections.shared()} /
 * {@code TxIngestActivity.shared()} process-wide seams and keeps {@code network-protocols} and
 * {@code node-diffusion} free of any consensus (store/verifier) dependency: the starters are
 * opaque {@link Consumer}{@code <Mux>}s capturing the boot-built session.
 *
 * <p><b>Flag-off invariant:</b> nothing is installed by default — {@link #localPerasSupport()} is
 * {@code false}, both starters are absent, and every consultation is a no-op identical to the
 * pre-Peras node. Only an explicit {@link #install} from a {@code --peras} boot changes any
 * behaviour, and even then a starter runs on a connection only when that connection's handshake
 * negotiated perasSupport ({@link Mux#acceptedPerasSupport()}).
 */
public final class PerasSessionRegistry {

  private static final System.Logger LOG = System.getLogger(PerasSessionRegistry.class.getName());

  private static volatile boolean localEnabled;
  private static volatile Consumer<Mux> responderStarter;
  private static volatile Consumer<Mux> initiatorStarter;

  private PerasSessionRegistry() {}

  /**
   * Install the boot session's wiring ({@code --peras} boots only). Either starter may be {@code
   * null} (that side then never spawns). Re-installing replaces the previous wiring.
   */
  public static void install(
      boolean localPerasSupport, Consumer<Mux> responderStarter, Consumer<Mux> initiatorStarter) {
    PerasSessionRegistry.responderStarter = responderStarter;
    PerasSessionRegistry.initiatorStarter = initiatorStarter;
    PerasSessionRegistry.localEnabled = localPerasSupport;
  }

  /** Clear all wiring (tests; a {@code --peras}-off boot simply never installs). */
  public static void clear() {
    responderStarter = null;
    initiatorStarter = null;
    localEnabled = false;
  }

  /** Whether this node locally offers/answers perasSupport (the {@code --peras} flag). */
  public static boolean localPerasSupport() {
    return localEnabled;
  }

  /**
   * Run the installed responder starter on {@code mux} iff one is installed AND the connection
   * negotiated perasSupport. A faulty starter is logged at WARNING and swallowed (fatal
   * nowhere): Peras diffusion is additive and must never break connection setup.
   *
   * @return {@code true} iff a starter ran
   */
  public static boolean startResponder(Mux mux) {
    Objects.requireNonNull(mux, "mux");
    Consumer<Mux> starter = responderStarter;
    if (starter == null || !mux.acceptedPerasSupport()) {
      return false;
    }
    try {
      starter.accept(mux);
      return true;
    } catch (RuntimeException starterFailure) {
      LOG.log(System.Logger.Level.WARNING, "Peras responder starter failed", starterFailure);
      return false;
    }
  }

  /** As {@link #startResponder(Mux)}, for the initiator (inbound/pull) side. */
  public static boolean startInitiator(Mux mux) {
    Objects.requireNonNull(mux, "mux");
    Consumer<Mux> starter = initiatorStarter;
    if (starter == null || !mux.acceptedPerasSupport()) {
      return false;
    }
    try {
      starter.accept(mux);
      return true;
    } catch (RuntimeException starterFailure) {
      LOG.log(System.Logger.Level.WARNING, "Peras initiator starter failed", starterFailure);
      return false;
    }
  }
}
