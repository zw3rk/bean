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
package com.zw3rk.bean.ledger.conway;

import java.util.EnumMap;
import java.util.Map;

/**
 * WS74-B: a default-off, per-phase counter of <b>base-UTxO lookups</b> made while a mempool admits
 * a transaction. A base lookup is a read that falls through an {@link OverlayUtxoMap} to its base
 * map — the live, decode-on-demand tip UTxO in production — which is exactly the cost the I6 at-cap
 * budget test ({@code Regression_at_cap_shed_oldest_is_bounded_and_incremental}) counts.
 *
 * <p>Each lookup is attributed to the phase most recently {@linkplain #enter entered} on the
 * measuring thread. Phases are sequential markers, not a stack: a marker opens a phase that lasts
 * until the next marker. The markers sit in {@link Mempool}'s admission path and in {@link
 * LedgerValidator#applyTransaction}.
 *
 * <p><b>Off by default.</b> No recorder is installed, so every hook is one static read and a null
 * check: no allocation, no lock, and no change of behaviour (a hook never alters control flow or a
 * value). {@link #start()} installs a recorder for the <em>calling thread only</em>; a hook on any
 * other thread ignores it, so concurrent work cannot pollute a measurement. One measurement at a
 * time per JVM — a second {@link #start()} replaces the first. This is a measurement seam (per the
 * instrument-first rule), not a production metric.
 */
final class AdmissionCostProbe {

  /** The admission phases a base lookup is attributed to, in admission order. */
  enum Phase {
    /** No marker entered yet on the measuring thread. */
    UNMARKED,
    /** {@code admitInternal}: decode, the withdrawal-rule pin, the duplicate check, the policy. */
    PREAMBLE,
    /** I6: choosing the shed root and its dependent closure (read-only). */
    SHED_SELECT,
    /** I6: undoing the closure's overlay contributions (journal + erase). */
    SHED_UNDO,
    /** The legacy O(pool) shed ({@code admitWithEviction}): its survivor replay and commit. */
    LEGACY_SHED,
    /** A withdrawal/certificate/governance candidate's account pass over the held set. */
    ACCOUNTS_PASS,
    /** The exec-units cap and phase-2 (its capture, its evaluation, and the plan it builds). */
    PHASE2,
    /** L-SDH: the script_data_hash check. */
    SCRIPT_INTEGRITY,
    /** Structural checks, validity interval, pool-retirement epoch, min fee and max size. */
    PRECHECKS,
    /** {@link LedgerValidator#applyTransaction}: the inputs exist ({@code BadInputsUTxO}). */
    INPUTS,
    /** {@link LedgerValidator#applyTransaction}: vkey and native-script witnesses. */
    WITNESSES,
    /**
     * NDC-2: UTXOW script well-formedness ({@link ScriptWellFormedness}), up to one flat decode per
     * distinct Plutus script of the transaction, run in {@code Mempool.validate} and again in
     * {@link LedgerValidator#applyTransaction}.
     */
    WELL_FORMED,
    /** {@link LedgerValidator#applyTransaction}: the {@link ScriptPurposePlan} (L-DISJ-ENABLE). */
    SCRIPT_PLAN,
    /** {@link LedgerValidator#applyTransaction}: the remaining phase-1 rules (TX-10 onwards). */
    PHASE1_RULES,
    /** {@link LedgerValidator#applyTransaction}: spend and produce, then the recorded effects. */
    APPLY,
    /** I6: restoring the overlay after a rejected candidate. */
    SHED_RESTORE,
    /** Removing the shed set (if any) and storing the accepted candidate. */
    COMMIT
  }

  /** The installed recorder, or null (the default: off). Written only by start/stop. */
  private static Recorder active;

  private AdmissionCostProbe() {}

  /** Open {@code phase} on this thread. A no-op unless this thread is measuring. */
  static void enter(Phase phase) {
    Recorder r = active;
    if (r != null && r.owner == Thread.currentThread()) {
      r.phase = phase;
    }
  }

  /** Count one base lookup against this thread's open phase. A no-op unless it is measuring. */
  static void baseLookup() {
    Recorder r = active;
    if (r != null && r.owner == Thread.currentThread()) {
      r.counts.merge(r.phase, 1L, Long::sum);
    }
  }

  /** This thread's open phase, or {@link Phase#UNMARKED} when it is not measuring. */
  static Phase currentPhase() {
    Recorder r = active;
    return r != null && r.owner == Thread.currentThread() ? r.phase : Phase.UNMARKED;
  }

  /** Whether any thread is measuring (a recorder is installed). */
  static boolean recording() {
    return active != null;
  }

  /** Start measuring on the calling thread, from {@link Phase#UNMARKED} with zero counts. */
  static void start() {
    active = new Recorder(Thread.currentThread());
  }

  /**
   * Stop measuring and return the per-phase lookup counts in phase order; a phase with no lookup is
   * absent. Empty when nothing was being measured.
   */
  static Map<Phase, Long> stop() {
    Recorder r = active;
    active = null;
    return r == null ? new EnumMap<>(Phase.class) : new EnumMap<>(r.counts);
  }

  private static final class Recorder {
    final Thread owner;
    final EnumMap<Phase, Long> counts = new EnumMap<>(Phase.class);
    Phase phase = Phase.UNMARKED;

    Recorder(Thread owner) {
      this.owner = owner;
    }
  }
}
