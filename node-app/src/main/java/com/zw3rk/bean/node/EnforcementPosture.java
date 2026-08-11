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

/**
 * The honest self-report of what the node actually enforces (HE-A3 / HE-E2, {@code
 * lode/plan/honest-enforcing-node.md}). Rendered at startup so an operator can see the true
 * per-layer × per-path posture — never a "fully validating node" claim that the wiring does not
 * back.
 *
 * <p>The facts it encodes, all verified against the code:
 *
 * <ul>
 *   <li><b>Header</b> — single-peer follow enforces only when {@code enforce} is on (the {@link
 *       HeaderMonitor} throws, HE-A1/A2); the multi-peer follow always enforces structurally (the
 *       per-peer {@code PeerHeaderValidator} excludes an invalid header from fork choice). So
 *       <b>multi-peer is the recommended enforcing topology</b> — a reject there means de-peer to a
 *       valid chain, not halt.
 *   <li><b>Phase-1</b> — the follow path enforces only when {@code enforce} is on ({@link
 *       BlockValidator}); the mempool always enforces.
 *   <li><b>Phase-2</b> — the follow path enforces when its resolved posture is on ({@link
 *       #resolvePhase2Enforce}; default-on under {@code enforce} since the HE-C6 flip, overridable
 *       per-layer via {@code -Dcardano.bean.phase2.enforce}); the mempool always enforces.
 * </ul>
 *
 * <p>Pure and deterministic so it is unit-tested directly; {@link #print} is the I/O wrapper.
 */
public final class EnforcementPosture {

  private EnforcementPosture() {}

  /**
   * Resolve whether the <b>block-path phase-2</b> validation enforces (recompute-and-reject) or
   * only monitors. HE-C6 flip (2026-06-27): with no explicit override, phase-2 <b>follows the
   * header/phase-1 enforce posture</b> (default-on under enforce) — now that the from-genesis
   * {@code is_valid} aggregate is byte-exact across all eras (HE-C5 discharged: per-epoch deployed
   * cost models + enacted protocol version made from-genesis a true oracle). An explicit {@code
   * -Dcardano.bean.phase2.enforce} value overrides — {@code =false} forces phase-2 monitor while
   * header + phase-1 still enforce (this layer's kill-switch), {@code =true} forces enforce in an
   * otherwise-monitor soak. Pure for unit testing; {@code override} is the raw system-property
   * string (null when unset). The mempool enforces phase-2 independently of this (admission cannot
   * fork).
   *
   * @param enforce the {@code BEAN_ENFORCE_VALIDATION} / {@code --enforce-validation} posture
   * @param override the {@code cardano.bean.phase2.enforce} system property, or null if unset
   */
  public static boolean resolvePhase2Enforce(boolean enforce, String override) {
    return override == null ? enforce : Boolean.parseBoolean(override);
  }

  /**
   * Exact contextual chain-extension enforcement changes acceptance, so it requires both the
   * existing global enforce posture and an explicit owner property. It is default-OFF.
   */
  public static boolean resolveExactChainExtensions(boolean enforce, String override) {
    return enforce && override != null && Boolean.parseBoolean(override);
  }

  /**
   * Pinned Mithril-root enforcement changes public follower bootstrap acceptance. It therefore
   * requires both the existing global enforce posture and an explicit owner property, and stays
   * default-OFF until its public-network differential has zero false rejects.
   */
  public static boolean resolvePinnedSnapshotRoots(boolean enforce, String override) {
    return enforce && override != null && Boolean.parseBoolean(override);
  }

  /**
   * Bootstrap-witness enforcement changes transaction acceptance. It therefore requires both the
   * global enforce posture and the explicit ADR-04 owner property, and is default-OFF.
   */
  public static boolean resolveBootstrapWitnesses(boolean enforce, String override) {
    return enforce && override != null && Boolean.parseBoolean(override);
  }

  /**
   * Render the posture banner.
   *
   * @param enforce the {@code BEAN_ENFORCE_VALIDATION} / {@code --enforce-validation} flag
   * @param multiPeer whether the follow runs the multi-peer diffusion layer ({@code
   *     --ledger-peers})
   * @param peerCount the number of follow peers (0 for the single-peer path)
   * @param phase2Enforce whether the block-path phase-2 enforces (see {@link
   *     #resolvePhase2Enforce})
   */
  public static String banner(
      boolean enforce, boolean multiPeer, int peerCount, boolean phase2Enforce) {
    String headerSingle = enforce ? "enforce (halts)" : "monitor";
    String headerMulti = "enforce (de-peers)"; // PeerHeaderValidator is always enforce-mode
    String phase1Follow = enforce ? "enforce (halts)" : "monitor";
    // HE-C6: phase-2 follow path now enforces under the posture; honest monitor caveat when off.
    String phase2Follow = phase2Enforce ? "enforce (halts)" : "MONITOR-only (trusts is_valid)";
    String topology =
        multiPeer
            ? ("multi-peer (" + peerCount + " peer" + (peerCount == 1 ? "" : "s") + ")")
            : "single-peer";
    StringBuilder b = new StringBuilder();
    b.append("══ enforcement posture ══════════════════════════════════════════\n");
    b.append(" topology : ").append(topology);
    if (!multiPeer) {
      b.append("   (multi-peer --ledger-peers is the recommended enforcing topology)");
    }
    b.append('\n');
    b.append(" header   : single-peer ")
        .append(headerSingle)
        .append("  |  multi-peer ")
        .append(headerMulti)
        .append('\n');
    b.append(" phase-1  : follow ").append(phase1Follow).append("  |  mempool enforce\n");
    b.append(" phase-2  : follow ").append(phase2Follow).append("  |  mempool enforce\n");
    if (enforce) {
      b.append(" note     : header + phase-1")
          .append(phase2Enforce ? " + phase-2" : "")
          .append(" enforce is DEFAULT-ON (rejects divergences). Kill-switch:")
          .append(" BEAN_ENFORCE_VALIDATION=0 or --monitor reverts to monitor mode")
          .append(phase2Enforce ? " (phase-2 alone: -Dcardano.bean.phase2.enforce=false)" : "")
          .append(".\n");
    } else {
      b.append(
          " note     : MONITOR mode — the BEAN_ENFORCE_VALIDATION=0/--monitor kill-switch is"
              + " engaged; follow validates and LOGS divergences but does not reject. Enforce is"
              + " the default.\n");
    }
    b.append("═════════════════════════════════════════════════════════════════");
    return b.toString();
  }

  /** Print {@link #banner} to stdout (the startup self-report). */
  public static void print(
      boolean enforce, boolean multiPeer, int peerCount, boolean phase2Enforce) {
    System.out.println(banner(enforce, multiPeer, peerCount, phase2Enforce));
  }
}
