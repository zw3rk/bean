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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wiring test for {@link N2cWiring} — the N2C query dispatcher promoted out of {@link
 * FullNodeMain#main} (REUSE-3). Covers the snapshot-less (from-genesis) shape: no snapshot state,
 * so the query state is chain-derived and {@code snapshotQueryState} is null, but the dispatcher a
 * cardano-cli talks to is still wired.
 */
final class N2cWiringTest {

  @Test
  void snapshotlessWiresAChainDerivedDispatcherWithNoSnapshotState(@TempDir Path dbDir)
      throws Exception {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dbDir.resolve("immutable")), 2160);
    ChainDbChainReader reader = new ChainDbChainReader(chainDb, false, new PendingHeaderBuffer());

    N2cWiring.QueryDispatch dispatch =
        N2cWiring.buildQueryDispatch(
            /* snapshotStateBytes= */ null, /* snapshotUtxo= */ null, reader, 2L, chainDb);

    assertNull(
        dispatch.snapshotQueryState(),
        "no snapshot ⇒ no SnapshotNodeQueryState (the governance/pv enactors stay disarmed)");
    assertNotNull(dispatch.queries(), "the N2C query dispatcher is wired even from genesis");

    chainDb.close();
  }
}
