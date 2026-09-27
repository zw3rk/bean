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

import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;

/**
 * Boot stage 1 of {@link FullNodeMain#run}: parse the configuration, read the genesis files, arm
 * the process-wide era switches, and resolve the network's constants and state directory.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run}; the stage runs first, before any
 * ledger state or fold site exists.
 */
final class BootConfigStage {

  private BootConfigStage() {}

  /**
   * Boot step: arm the Dijkstra transaction-level projection for this process. It must run before
   * the first fold site is built. Moved verbatim from {@link FullNodeMain#run}.
   */
  static void armTransactionLevelProjection() {
    // HOW THIS NODE FOLDS A TRANSACTION'S LEVELS. `consensus` and `ledger-dijkstra` are both
    // ADR-0009 layer 4, so a consensus fold may not call the Dijkstra decoder; it calls the
    // ledger-conway TxLevelProjection seam instead, and this is where the composition root supplies
    // the Dijkstra implementation. Armed unconditionally and for every network: the projection
    // claims ONLY bodies that actually carry sub_transactions (body key 23), which exist on no
    // pre-Dijkstra chain, so a Conway/preprod/preview follow is byte-identical either way. Without
    // this line a Dijkstra hierarchy is contained rather than folded — the follow survives, but σ
    // carries a counted hole and forging stays quarantined (the 2026-09-16 magic-164 posture).
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
  }
}
