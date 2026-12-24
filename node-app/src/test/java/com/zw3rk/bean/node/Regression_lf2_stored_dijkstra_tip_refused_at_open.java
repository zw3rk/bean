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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF2, step 7 (gate G2 of the Leios flag), at open, as released by cardano-node 12.0.0: a store
 * whose tip is a Dijkstra block opens in every process, flag or none ({@code #6822} released
 * PV12/Dijkstra; originally a flagless boot refused it by name). The boot path through the
 * recovered volatile suffix is pinned by {@code Lf2StoredDijkstraChainBootHarnessTest}.
 *
 * <p>The rule: without {@code ExperimentalHardForksEnabled} a node's ledger never leaves Conway
 * (cardano-node 11.0.1 {@code cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}; Conway
 * 9..11, Dijkstra 12..12 in cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:127-141} and {@code
 * cardano-ledger-conway-1.22.1.0} {@code :126-140}), and it refuses a block of another era ({@code
 * HardForkLedgerErrorWrongEra}, ouroboros-consensus {@code release-ouroboros-consensus-3.0.1.0}
 * {@code Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:246-258}).
 */
final class Regression_lf2_stored_dijkstra_tip_refused_at_open {

  @TempDir Path dir;

  private ChainDb storeWithDijkstraTip() {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    assertTrue(db.addBlock(Lf2StoredDijkstraChainBootHarnessTest.dijkstraBlock(0, 100)));
    return db;
  }

  /** (+) Since 12.0.0 (#6822) a store with a Dijkstra tip opens, flag or none; nothing counted. */
  @Test
  void aStoreWithADijkstraTipOpens() {
    try (ChainDb db = storeWithDijkstraTip()) {
      long before = DijkstraIntake.refused(DijkstraIntake.Intake.STORED_BLOCK);
      assertDoesNotThrow(
          () -> StorageStage.refuseAStoredDijkstraChain(db, DijkstraIntake.refusedTotal()));
      assertEquals(before, DijkstraIntake.refused(DijkstraIntake.Intake.STORED_BLOCK));
    }
  }

  /** (+) An empty store opens, as before. */
  @Test
  void anEmptyStoreAlwaysOpens() {
    try (ChainDb empty = new ChainDb(new ImmutableDb(dir.resolve("empty")), 2)) {
      assertDoesNotThrow(
          () -> StorageStage.refuseAStoredDijkstraChain(empty, DijkstraIntake.refusedTotal()));
    }
  }
}
