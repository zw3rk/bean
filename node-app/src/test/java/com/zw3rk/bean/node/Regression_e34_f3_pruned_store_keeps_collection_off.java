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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E34-F3: the boot marks the EB sidecar's certified set complete only when the from-genesis replay
 * actually walked from genesis. A front-pruned store makes the replay refuse (STO25-1) and mark no
 * certified EB; arming collection then would drop every certified closure below the fold point.
 */
final class Regression_e34_f3_pruned_store_keeps_collection_off {

  private static ChainDb open(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  private static void add(ChainDb db, long blockNo) {
    byte[] hash = new byte[32];
    hash[0] = (byte) blockNo;
    byte[] prev = db.tip().map(ImmutableDb.StoredBlock::hash).orElse(new byte[0]);
    db.addBlock(
        new ChainDb.Block(
            blockNo, 100L * (blockNo + 1), hash, prev, new byte[] {(byte) blockNo}, new byte[1]));
  }

  @Test
  void minus_aPrunedStoreLeavesTheCertifiedSetIncomplete(@TempDir Path dir) {
    try (ChainDb db = open(dir.resolve("chain"));
        EbTxStore store = new EbTxStore(dir.resolve("ebtx"))) {
      add(db, 5);
      add(db, 6);
      assertFalse(db.holdsGenesis(), "the store must model a front-pruned chain");
      assertFalse(SnapshotBoot.markCertifiedSetAfterReplay(db, store));
      assertFalse(store.certifiedSetComplete(), "collection must stay off on a pruned store");
    }
  }

  @Test
  void plus_aGenesisHoldingStoreArmsCollection(@TempDir Path dir) {
    try (ChainDb db = open(dir.resolve("chain"));
        EbTxStore store = new EbTxStore(dir.resolve("ebtx"))) {
      add(db, 0);
      add(db, 1);
      assertTrue(SnapshotBoot.markCertifiedSetAfterReplay(db, store));
      assertTrue(store.certifiedSetComplete());
    }
  }

  @Test
  void plus_aColdEmptyStoreArmsCollection(@TempDir Path dir) {
    try (ChainDb db = open(dir.resolve("chain"));
        EbTxStore store = new EbTxStore(dir.resolve("ebtx"))) {
      assertTrue(SnapshotBoot.markCertifiedSetAfterReplay(db, store));
      assertTrue(store.certifiedSetComplete());
    }
  }
}
