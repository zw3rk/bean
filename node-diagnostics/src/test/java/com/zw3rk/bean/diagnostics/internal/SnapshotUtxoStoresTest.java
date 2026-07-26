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
package com.zw3rk.bean.diagnostics.internal;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SnapshotUtxoStoresTest {

  @Test
  void pureRelayBuildsNoBaseOrOverlay(@TempDir Path dbDir) throws Exception {
    SnapshotUtxoStores.Stores stores =
        SnapshotUtxoStores.build(
            dbDir,
            null,
            0,
            null,
            null,
            new LedgerPoint(0, new byte[32]),
            new RejectingBaseFactory());

    assertNull(stores.rawUtxo());
    assertNull(stores.snapshotUtxo());
    assertFalse(stores.overlayResumed());
  }

  private static final class RejectingBaseFactory
      implements SnapshotUtxoStores.RawBaseFactory {

    @Override
    public RawUtxoStore fromTables(Path tablesFile, int networkId, Path utxoDir)
        throws IOException {
      throw new AssertionError("pure relay must not build a tables base");
    }

    @Override
    public RawUtxoStore fromGenesis(Path shelleyGenesisFile, Path utxoDir) throws IOException {
      throw new AssertionError("pure relay must not build a genesis base");
    }
  }
}
