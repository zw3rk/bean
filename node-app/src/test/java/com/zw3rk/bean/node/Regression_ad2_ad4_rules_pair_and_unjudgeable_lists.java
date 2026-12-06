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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * AD2: {@code rulesForEpoch} read the parameters and the enacted major in two separately locked
 * steps, so a concurrent enactment could pair new parameters with the old major. AD4: an
 * unjudgeable leg's judgement must carry empty divergence lists (the contract), even when
 * divergences were collected before the leg opened.
 */
final class Regression_ad2_ad4_rules_pair_and_unjudgeable_lists {

  private static final long EPOCH = 5;

  /** Parameters whose maxTxExUnits.mem names the generation {@code g}. */
  private static ProtocolParams params(long g) {
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0,
        1_000_000L + g, 10_000_000_000L, 0, CostModels.EMPTY, Ratio.ZERO, Ratio.ZERO, 0,
        0, 0);
  }

  /** (+) With no concurrent writer, the pair resolved is the one recorded. */
  @Test
  void ad2QuiescentPairIsTheRecordedOne() {
    BlockValidator v = new BlockValidator(new HashMap<>(), params(0), -1, true);
    v.setEnactedProtocolMajor(() -> 9);
    v.refreshProtocolParams(EPOCH, params(7), 7);
    BlockValidator.Rules r = v.rulesForEpoch(EPOCH);
    assertEquals(1_000_007L, r.params().maxTxExUnitsMem());
    assertEquals(7, r.major());
  }

  /** (-)/regression: while a writer flips (params, major) pairs, a reader never sees a torn pair. */
  @Test
  void ad2ConcurrentEnactmentNeverTearsTheRulesPair() throws Exception {
    BlockValidator v = new BlockValidator(new HashMap<>(), params(0), -1, true);
    v.setEnactedProtocolMajor(() -> 0);
    v.refreshProtocolParams(EPOCH, params(0), 0);
    AtomicBoolean stop = new AtomicBoolean();
    AtomicReference<String> torn = new AtomicReference<>();
    Thread writer =
        new Thread(
            () -> {
              for (int g = 1; !stop.get(); g++) {
                v.refreshProtocolParams(EPOCH, params(g), g);
              }
            });
    writer.start();
    try {
      long deadline = System.nanoTime() + 1_500_000_000L;
      while (System.nanoTime() < deadline && torn.get() == null) {
        BlockValidator.Rules r = v.rulesForEpoch(EPOCH);
        long generation = r.params().maxTxExUnitsMem() - 1_000_000L;
        if (generation != r.major()) {
          torn.set("params generation " + generation + " with major " + r.major());
        }
      }
    } finally {
      stop.set(true);
      writer.join();
    }
    assertEquals(null, torn.get(), "AD2: torn rules pair");
  }

  /** (-) AD4: divergences collected before an unjudgeable leg are not carried beside it. */
  @Test
  void ad4UnjudgeableJudgementHasEmptyLists() {
    List<String> phase1 = new ArrayList<>(List.of("slot 10: alone-closure divergence"));
    List<String> phase2 = new ArrayList<>(List.of("phase-2 divergence"));
    BlockValidator.BranchJudgement j =
        BlockValidator.unjudgeableJudgement(phase1, phase2, 3, "no verdict").judgement();
    assertNotNull(j.unjudgeable());
    assertTrue(j.phase1().isEmpty(), "AD4: phase1 empty beside unjudgeable");
    assertTrue(j.phase2().isEmpty());
    assertEquals(3, j.pastBoundary());
  }

  /** (+) AD4: the ordinary judgement path is untouched (lists survive when judgeable). */
  @Test
  void ad4JudgeableJudgementKeepsItsLists() {
    BlockValidator.BranchJudgement j =
        new BlockValidator.BranchJudgement(List.of("d"), List.of(), 1, 0, null);
    assertEquals(List.of("d"), j.phase1());
  }
}
