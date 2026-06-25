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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.index.backend.ProjectionBundleStore;
import com.zw3rk.bean.index.backend.ProjectionSeed;
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.dex.DexPoolTracker;
import com.zw3rk.bean.index.dex.DexTradeTracker;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.ledger.conway.GovState;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

final class BeanIndexProjectionAssemblyTest {

  @Test
  void restoredProjectionBundleSubscribesToLiveFollowAndRollback() throws Exception {
    IndexPoint base = Fixtures.point(100, 0xA1);
    ProjectionSeed seed =
        new ProjectionSeed(true, List.of(), Optional.of(emptyBundleAt(base)));
    ChainEventBus bus = new ChainEventBus();

    BeanIndexMain.RuntimeProjections projections =
        BeanIndexMain.assembleRuntimeProjections(
            Map.of("--backend", "lsm"), bus, new InMemoryIndex(), "preview", seed);

    assertEquals(4, bus.subscriberCount(), "handle, DEX pool, DEX trade, ledger subscribers");
    assertTips(base, projections);

    IndexPoint live = Fixtures.point(200, 0xB2);
    bus.publish(new ChainEvent.RollForward(new IngestBlock(live, 2, List.of())));
    assertTips(live, projections);

    bus.publish(new ChainEvent.RollBackward(base));
    assertTips(base, projections);
  }

  private static void assertTips(
      IndexPoint expected, BeanIndexMain.RuntimeProjections projections) {
    assertEquals(expected, projections.handleIndex().tip().orElseThrow());
    assertEquals(expected, projections.dexPools().tip().orElseThrow());
    assertEquals(expected, projections.dexTrades().tip().orElseThrow());
    assertEquals(expected, projections.ledgerProjection().tip().orElseThrow());
  }

  private static ProjectionBundleStore.Bundle emptyBundleAt(IndexPoint tip) {
    return new ProjectionBundleStore.Bundle(
        new HandleIndex.Snapshot(AdaHandle.allPolicies(), tip, Map.of()),
        new DexPoolTracker.Snapshot(tip, Map.of()),
        new DexTradeTracker.Snapshot(tip, Map.of(), Map.of(), Map.of()),
        new LedgerProjection.Snapshot(
            tip,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Set.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            GovState.EMPTY));
  }
}
