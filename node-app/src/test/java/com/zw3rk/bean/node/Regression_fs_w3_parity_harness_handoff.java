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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.node.bench.CatchUpParityRun;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Driver;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Outcome;
import com.zw3rk.bean.node.bench.CatchUpParityRun.Plan;
import com.zw3rk.bean.node.bench.StateDigest;
import com.zw3rk.bean.node.sync.SettledCatchUpStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Run-level tests of the handoff gate (review of FS-W3), on the production composition: a stage
 * whose handoff writer refuses, or says it wrote and wrote nothing, fails the gate; the
 * conventional driver never runs the stage's writer. Booted, so it runs in {@code bootHarnessTest}.
 */
final class Regression_fs_w3_parity_harness_handoff {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  private static Outcome run(
      Path dir, String name, Plan plan, com.zw3rk.bean.node.sync.SettledCatchUpBoot.Handoff w)
      throws Exception {
    Path d = Files.createDirectories(dir.resolve(name));
    return CatchUpParityRun.run(
        ParityFixtures.boot(d),
        ParityFixtures.chain(40, Set.of()),
        plan,
        PREVIEW,
        (comp, sink) -> new SettledCatchUpStore.Checks(null, null, null, comp.applier(sink)),
        w);
  }

  @Test
  void aStageWhoseHandoffWriterRefusesFailsTheGate(@TempDir Path dir) throws Exception {
    Outcome conventional = run(dir, "a", Plan.of(Driver.CONVENTIONAL, false, 10, 0), null);
    Outcome stage = run(dir, "b", Plan.of(Driver.STAGE, false, 10, 0), tip -> false);
    List<String> problems = StateDigest.gate(conventional.digest(), stage.digest());
    assertTrue(problems.stream().anyMatch(p -> p.contains("writer refused")), problems.toString());
  }

  @Test
  void aStageWhoseHandoffWriterWritesNothingFailsTheGate(@TempDir Path dir) throws Exception {
    Outcome conventional = run(dir, "a", Plan.of(Driver.CONVENTIONAL, false, 10, 0), null);
    Outcome stage = run(dir, "b", Plan.of(Driver.STAGE, false, 10, 0), tip -> true);
    List<String> problems = StateDigest.gate(conventional.digest(), stage.digest());
    assertTrue(
        problems.stream().anyMatch(p -> p.contains("no nonce checkpoint file")),
        problems.toString());
  }

  @Test
  void aStageWhoseHandoffWriterIsAbsentIsNotCheckedButSaysSo(@TempDir Path dir) throws Exception {
    // Checks off and no writer: nothing to hold (the settled-checkpoint variant), and no claim.
    Outcome stage = run(dir, "b", Plan.of(Driver.STAGE, false, 10, 0), null);
    assertFalse(stage.digest().items().containsKey("run.handoffRequired"));
  }

  @Test
  void theConventionalDriverNeverRunsTheStagesHandoffWriter(@TempDir Path dir) throws Exception {
    AtomicInteger calls = new AtomicInteger();
    Outcome conventional =
        run(
            dir,
            "a",
            Plan.of(Driver.CONVENTIONAL, false, 10, 0),
            tip -> {
              calls.incrementAndGet();
              return true;
            });
    assertEquals(0, calls.get(), "a conventional node writes no handoff checkpoint");
    assertEquals("false", conventional.digest().items().get("H.file.nonce.present"));
  }
}
