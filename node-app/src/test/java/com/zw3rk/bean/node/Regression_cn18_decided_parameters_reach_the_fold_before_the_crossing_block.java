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

import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTING_BLOCK;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CN18. The RATIFY monitor's pre-block capture hands the parameter array the boundary puts in force
 * to a hook, before governance folds the crossing block (cardano-ledger {@code
 * Conway/Rules/Epoch.hs:371-375}: HARDFORK runs in the tick, before BBODY). {@code GovernanceBoot}
 * wires the hook to the governance tracker's major. Production wiring ({@link
 * Ws58ChainFixtures#boot}): P1 enacts a new parameter array entering epoch 2.
 */
final class Regression_cn18_decided_parameters_reach_the_fold_before_the_crossing_block {

  private static void apply(BlockSink sink, byte[][][] bodies, int i) {
    sink.applyBlock(Ws58ChainFixtures.point(i), Ws58ChainFixtures.block(bodies[i]));
  }

  /** (+) The crossing block's capture delivers the decided array, once, before the fold. */
  @Test
  void theCrossingBlocksCaptureDeliversTheDecidedArrayOnce(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    List<byte[]> seen = new ArrayList<>();
    node.monitor().setOnDecidedBeforeFold(seen::add);
    byte[][][] bodies = Ws58ChainFixtures.bodies();

    for (int i = 0; i < ENACTING_BLOCK; i++) {
      apply(node.sink(), bodies, i);
    }
    int before = seen.size(); // earlier boundaries of the chain deliver their own arrays

    node.monitor().captureGovernanceBeforeCrossingBlock(Ws58ChainFixtures.point(ENACTING_BLOCK));
    assertEquals(before + 1, seen.size(), "the capture ahead of the fold already delivers it");
    assertTrue(seen.get(before).length > 0);

    apply(node.sink(), bodies, ENACTING_BLOCK);
    assertEquals(before + 1, seen.size(), "the same epoch's capture gate is closed: once");

    // (-) a second capture inside the epoch (the next block) delivers nothing.
    node.monitor().captureGovernanceBeforeCrossingBlock(Ws58ChainFixtures.point(ENACTING_BLOCK));
    assertEquals(before + 1, seen.size());
  }

  /** Regression: a throwing hook never stops the block; the post-fold sink still adopts. */
  @Test
  void aThrowingHookDoesNotStopTheCrossingBlock(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    node.monitor()
        .setOnDecidedBeforeFold(
            pp -> {
              throw new IllegalStateException("hook exploded");
            });
    byte[][][] bodies = Ws58ChainFixtures.bodies();

    for (int i = 0; i <= ENACTING_BLOCK; i++) {
      apply(node.sink(), bodies, i);
    }

    assertEquals(
        Ws58ChainFixtures.ENACTED_LIFETIME,
        node.monitor().currentGovActionLifetime(),
        "the crossing block folded and the boundary was enacted");
  }
}
