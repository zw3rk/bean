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

import com.zw3rk.bean.node.bench.StateDigest;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The gate over a stage's handoff checkpoint (review of FS-W3): a refused or wrong nonce handoff
 * must fail the gate, and the nonce checkpoint file is held against the header validator's tuple,
 * not against another copy of itself.
 */
final class Regression_fs_w3_handoff_gate {

  private static final String ETA = "aa".repeat(32);

  /** A stage digest that wrote its handoff file, equal to its header validator at H. */
  private static StateDigest stage() {
    StateDigest d = StateDigest.empty();
    d.put("run.driver", "STAGE").put("run.fullChecks", true);
    d.put("run.handoffRequired", true).put("run.handoffWritten", true);
    d.put("H.chain.tip", "100:7:" + "bb".repeat(32));
    d.put("H.nonce.epoch", 5).put("H.nonce.eta", ETA).put("H.nonce.evolving", "01");
    d.put("H.nonce.candidate", "02").put("H.nonce.lab", "03").put("H.nonce.lastEpochBlock", "04");
    d.put("H.nonce.opcert.count", 2).put("H.nonce.opcert.sha256", "cc".repeat(32));
    d.put("H.nonce.lastFoldedSlot", 100);
    d.put("H.file.nonce.present", true).put("H.file.nonce.point", "100:" + "bb".repeat(32));
    d.put("H.file.nonce.epoch", 5).put("H.file.nonce.eta", ETA);
    d.put("H.file.nonce.evolving", "01").put("H.file.nonce.candidate", "02");
    d.put("H.file.nonce.lab", "03").put("H.file.nonce.lastEpochBlock", "04");
    d.put("H.file.nonce.opcert.count", 2).put("H.file.nonce.opcert.sha256", "cc".repeat(32));
    return d;
  }

  /** The conventional side: the same validator tuple, and no file, as a conventional node has. */
  private static StateDigest conventional() {
    return stage().without("run.handoff", "H.file.");
  }

  @Test
  void aStageThatLeftTheValidatorsTupleHoldsTheGate() {
    assertEquals(List.of(), StateDigest.gate(conventional(), stage()));
  }

  @Test
  void aRefusedHandoffWriterFailsTheGate() {
    StateDigest refused = stage().put("run.handoffWritten", false);
    List<String> problems = StateDigest.gate(conventional(), refused);
    assertTrue(problems.stream().anyMatch(p -> p.contains("writer refused")), problems.toString());
  }

  @Test
  void aMissingCheckpointFileFailsTheGate() {
    StateDigest none = stage().put("H.file.nonce.present", false);
    List<String> problems = StateDigest.gate(conventional(), none);
    assertTrue(
        problems.stream().anyMatch(p -> p.contains("no nonce checkpoint file")),
        problems.toString());
  }

  @Test
  void aCheckpointWithAnotherEtaThanTheValidatorFailsTheGate() {
    StateDigest wrong = stage().put("H.file.nonce.eta", "dd".repeat(32));
    List<String> problems = StateDigest.gate(conventional(), wrong);
    assertTrue(problems.stream().anyMatch(p -> p.contains("eta=")), problems.toString());
  }

  @Test
  void aCheckpointAtAnotherPointThanTheTipFailsTheGate() {
    StateDigest wrong = stage().put("H.file.nonce.point", "99:" + "bb".repeat(32));
    assertFalse(StateDigest.gate(conventional(), wrong).isEmpty());
  }

  @Test
  void aStageWithoutAValidatorTupleCannotHoldTheFileAgainstAnything() {
    StateDigest blind = stage().without("H.nonce.");
    assertFalse(StateDigest.gate(blind, blind).isEmpty(), "full checks on, no reference at H");
  }

  @Test
  void aValidatorThatDisagreesWithTheConventionalOneFailsTheGate() {
    StateDigest other =
        stage().put("H.nonce.eta", "ee".repeat(32)).put("H.file.nonce.eta", "ee".repeat(32));
    List<String> problems = StateDigest.gate(conventional(), other);
    assertTrue(problems.stream().anyMatch(p -> p.startsWith("H.nonce.eta")), problems.toString());
  }

  @Test
  void aRunThatRequiresNoHandoffHasNoHandoffProblem() {
    assertEquals(List.of(), conventional().handoffProblems("A"));
  }
}
