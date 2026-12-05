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
package com.zw3rk.bean.plutus.uplc;

/**
 * Which plutus release's evaluator rules a phase-2 evaluation follows.
 *
 * <p>cardano-ledger hands its own major protocol version to plutus, unchanged, to decode and to
 * evaluate a script (cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Language.hs:565-577}; the same at {@code
 * d93c6546} and {@code 505fa722}). What happens at that protocol version is the linked plutus
 * release's: its builtin, Plutus Core version and semantics-variant tables, and how it builds the
 * machine. Two releases matter:
 *
 * <ul>
 *   <li>plutus <b>1.68.0.0</b> ({@code 0768946c}), linked by the live Leios testnet (cardano-ledger
 *       {@code d93c6546}). Its PlutusV1-V3 tables have no row above {@code vanRossemPV} (11), and
 *       it builds the machine from the protocol version alone ({@code
 *       PlutusLedgerApi/Common/Eval.hs:127-134}, {@code toMachineParameters pv}).
 *   <li>plutus <b>1.71.0.0</b> ({@code 261766ad}), linked by rc-2026w41 (cardano-ledger {@code
 *       505fa722}). It adds the {@code dijkstraPV} (12) rows for every language and builds the
 *       machine from the protocol version <em>and</em> the program's Plutus Core version ({@code
 *       Eval.hs:133-148}, {@code toMachineParameters pv plcVersion}).
 * </ul>
 *
 * <p>The ledger chooses the value from the Leios prototype generation, never from the protocol
 * version: both networks run Dijkstra at protocol version 12, and only the generation says which
 * release judges it.
 */
public enum PlutusRules {

  /**
   * plutus 1.68.0.0: the live Leios testnet (generations W35 and W36), and the rules of every
   * process that arms no later generation. Up to protocol version 11 it reads every table at the
   * ledger's protocol version, as bean always has.
   */
  LEGACY_1_68,

  /** plutus 1.71.0.0: rc-2026w41 (generations W42 through W45). */
  DIJKSTRA_1_71,

  /**
   * plutus 1.73.0.0: rc-2026w49 (generation W49, ouroboros-leios {@code b7e5a9447}). Adds the
   * batch-7 builtins (tags 101..105, live at Dijkstra PV 12 in every language), the 1.73 {@code
   * keepPolicies}/{@code dropPolicies} filter bounds, the recalibrated {@code unionValue} costs,
   * the every-PV deserialisation limits, and the PV≥12 scope check.
   */
  DIJKSTRA_1_73;

  /**
   * The major protocol version this release reads its tables at when the ledger is at {@code
   * ledgerMajor}: the protocol version the decoder, the cost-model template selection and the
   * machine are given. Under 1.68 a ledger protocol version above {@code vanRossemPV} is read as
   * {@code vanRossemPV}, which is exactly what 1.68 does there for PlutusV1-V3 (it has no later
   * row); under 1.71 and 1.73 it is the ledger's own. Idempotent.
   */
  public int protocolVersion(int ledgerMajor) {
    return switch (this) {
      case LEGACY_1_68 -> Math.min(ledgerMajor, CostModelFromFlat.VAN_ROSSEM_PV);
      case DIJKSTRA_1_71, DIJKSTRA_1_73 -> ledgerMajor;
    };
  }

  /**
   * Whether this release's evaluator follows the plutus 1.73 semantics (batch-7 builtins, 1.73
   * value-filter bounds): exactly the W49 release.
   */
  public boolean isDijkstra173() {
    return this == DIJKSTRA_1_73;
  }
}
