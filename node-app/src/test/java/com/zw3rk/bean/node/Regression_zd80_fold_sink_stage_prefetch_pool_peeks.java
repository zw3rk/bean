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

import com.zw3rk.bean.node.leios.LeiosClosurePrefetchPool;
import com.zw3rk.bean.storage.EbTxStore;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD80 at the wiring seam: the pool {@link FoldSinkStage#closurePrefetchPool} builds must consult
 * the peek resolver, so an announce-time "already held?" never marks the EB certified.
 */
final class Regression_zd80_fold_sink_stage_prefetch_pool_peeks {

  /** (+) scheduling an announced EB through the stage's pool leaves it collectable. */
  @Test
  void theStagesPoolLeavesAnAnnouncedEbUncertified(@TempDir Path dir) throws Exception {
    byte[] eb = new byte[32];
    try (EbTxStore sidecar = new EbTxStore(dir)) {
      sidecar.put(100L, eb, List.of(new byte[] {1, 2, 3}));
      sidecar.markCertifiedSetComplete();
      LeiosClosurePrefetchPool pool =
          FoldSinkStage.closurePrefetchPool(
              (slot, hash) -> false, EbFoldingBlockSink.ClosureResolver.NONE, sidecar, null);
      pool.schedule(100L, eb);
      assertEquals(1, sidecar.pruneUncertifiedBelow(1_000L), "still uncertified, so collected");
    }
  }
}
