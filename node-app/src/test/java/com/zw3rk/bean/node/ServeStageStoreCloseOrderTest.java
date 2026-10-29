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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * E33: the forge's own EB closure persist is queued off the forge thread. At shutdown that queue
 * must drain BEFORE the EB tx sidecar closes, or the queued put hits a closed store and is dropped
 * although the settled fold and the next boot rely on the sidecar.
 */
final class ServeStageStoreCloseOrderTest {

  @Test
  void theDemoObserverDrainsBeforeTheSidecarCloses() {
    List<String> order = new ArrayList<>();
    int failed =
        FullNodeMain.runIsolatedShutdownSteps(
            ServeStage.storeCloseSteps(
                () -> order.add("drain"),
                () -> order.add("rawUtxo"),
                () -> order.add("sidecar"),
                () -> order.add("chainDb")));
    assertEquals(0, failed);
    assertEquals(List.of("rawUtxo", "drain", "sidecar", "chainDb"), order);
  }

  @Test
  void aFailingDrainStillClosesTheSidecarAndChainDb() {
    List<String> order = new ArrayList<>();
    int failed =
        FullNodeMain.runIsolatedShutdownSteps(
            ServeStage.storeCloseSteps(
                () -> {
                  throw new IllegalStateException("drain failed");
                },
                () -> order.add("rawUtxo"),
                () -> order.add("sidecar"),
                () -> order.add("chainDb")));
    assertEquals(1, failed);
    assertEquals(List.of("rawUtxo", "sidecar", "chainDb"), order);
  }
}
