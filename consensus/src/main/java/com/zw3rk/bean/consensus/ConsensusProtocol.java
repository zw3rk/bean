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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.network.protocols.era.Era;

/**
 * The consensus protocol an era's blocks are produced and validated under — the dimension that
 * header validation dispatches on for genesis sync (M8.2). Cardano has had <b>three</b>:
 *
 * <ul>
 *   <li>{@link #BYRON_OBFT} — Byron: Ouroboros-Classic / Permissive BFT. Round-robin over the
 *       federated genesis delegates; no VRF/KES.
 *   <li>{@link #TPRAOS} — Shelley/Allegra/Mary/Alonzo: Transitional Praos. An 11-field header with
 *       <b>two</b> VRF certs (nonce + leader) and an overlay/{@code d} leader schedule.
 *   <li>{@link #PRAOS} — Babbage onward (incl. Conway, Dijkstra): Praos. The 10-field header with a
 *       single VRF result — what bean's {@link HeaderValidator} implements today.
 * </ul>
 *
 * <p>The TPraos→Praos discontinuity is the Alonzo→Babbage (Vasil) fork — it is selected by the era,
 * not by {@code d}. Source: the genesis-sync research digest (§3) and {@code
 * lode/plan/sync-from-genesis.md}. {@link #implemented} mirrors {@link Era#codecsImplemented()}:
 * only Praos has a validator today; TPraos and OBFT are deferred (M8.2), so dispatch can fail loud
 * on an unimplemented protocol.
 */
public enum ConsensusProtocol {

  /** Byron — Ouroboros-Classic / Permissive BFT. Not yet implemented (M8.2). */
  BYRON_OBFT("Ouroboros-Classic / Permissive BFT", false),

  /**
   * Shelley→Alonzo — Transitional Praos (two VRF certs + overlay/{@code d}). Not yet implemented
   * (M8.2).
   */
  TPRAOS("Transitional Praos (TPraos)", false),

  /** Babbage onward — Praos (single VRF result). Implemented (bean's {@link HeaderValidator}). */
  PRAOS("Praos", true);

  private final String displayName;
  private final boolean implemented;

  ConsensusProtocol(String displayName, boolean implemented) {
    this.displayName = displayName;
    this.implemented = implemented;
  }

  /** Human-readable protocol name (for logs/errors). */
  public String displayName() {
    return displayName;
  }

  /**
   * Whether bean implements a header validator for this protocol (Praos yes; TPraos/OBFT deferred).
   */
  public boolean implemented() {
    return implemented;
  }

  /** The consensus protocol that governs the given era's headers. Exhaustive over {@link Era}. */
  public static ConsensusProtocol forEra(Era era) {
    return switch (era) {
      case BYRON -> BYRON_OBFT;
      case SHELLEY, ALLEGRA, MARY, ALONZO -> TPRAOS;
      case BABBAGE, CONWAY, DIJKSTRA -> PRAOS;
    };
  }
}
