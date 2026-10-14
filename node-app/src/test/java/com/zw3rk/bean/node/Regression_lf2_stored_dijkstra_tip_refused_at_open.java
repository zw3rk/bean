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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.era.DijkstraIntake;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF2, step 7 (gate G2 of the Leios flag), at open: the tip of the opened store decides whether it
 * holds a Dijkstra chain (eras only move forward along a chain). A node without {@code --leios}
 * refuses such a store by name; with the flag, or on a Conway tip, the store opens. The boot path
 * through the recovered volatile suffix is pinned by {@code Lf2StoredDijkstraChainBootHarnessTest}.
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

  @AfterEach
  void restore() {
    Era.enableDijkstra(true);
  }

  private ChainDb storeWithDijkstraTip() {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2);
    assertTrue(db.addBlock(Lf2StoredDijkstraChainBootHarnessTest.dijkstraBlock(0, 100)));
    return db;
  }

  /** (−) Without the flag a store whose tip is a Dijkstra block is refused at open. */
  @Test
  void withoutLeiosAStoreWithADijkstraTipIsRefused() {
    try (ChainDb db = storeWithDijkstraTip()) {
      Era.enableDijkstra(false);
      long before = DijkstraIntake.refused(DijkstraIntake.Intake.STORED_BLOCK);
      DijkstraIntake.Refused refused =
          assertThrows(
              DijkstraIntake.Refused.class,
              () -> StorageStage.refuseAStoredDijkstraChain(db, DijkstraIntake.refusedTotal()));
      assertEquals(DijkstraIntake.Intake.STORED_BLOCK, refused.intake());
      assertEquals(before + 1, DijkstraIntake.refused(DijkstraIntake.Intake.STORED_BLOCK));
    }
  }

  /** (+) With the flag the same store opens; an empty store opens without it. */
  @Test
  void withLeiosTheStoreOpensAndAnEmptyStoreAlways() {
    try (ChainDb db = storeWithDijkstraTip()) {
      Era.enableDijkstra(true);
      assertDoesNotThrow(
          () -> StorageStage.refuseAStoredDijkstraChain(db, DijkstraIntake.refusedTotal()));
    }
    try (ChainDb empty = new ChainDb(new ImmutableDb(dir.resolve("empty")), 2)) {
      Era.enableDijkstra(false);
      assertDoesNotThrow(
          () -> StorageStage.refuseAStoredDijkstraChain(empty, DijkstraIntake.refusedTotal()));
    }
  }
}
