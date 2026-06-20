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
package com.zw3rk.bean.testkit;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.function.BooleanSupplier;

/**
 * The reject-side test harness (HE-D in {@code lode/plan/honest-enforcing-node.md}).
 *
 * <p><b>Why this exists.</b> A monitor-mode soak against the real chain only proves the
 * <em>accept</em> side — bean accepts what the network accepted. It can never prove the
 * <em>reject</em> side, because the chain contains no invalid blocks. An honest enforcing node must
 * also <em>reject</em> exactly what the network rejects. The reject corpus manufactures
 * known-invalid inputs (one per verdict class) and asserts bean rejects each. A green reject-corpus
 * suite is the gate for flipping a validation layer from monitor to enforce.
 *
 * <p><b>Conventions.</b>
 *
 * <ul>
 *   <li>Reject-corpus suites are named {@code *RejectCorpusTest} and are run together by {@code
 *       make verify-rejects}.
 *   <li>Each vector has a stable name — by convention {@code <layer>/<VerdictClass>} (e.g. {@code
 *       phase1/BadInputsUTxO}, {@code header/wrong-vrf}) — surfaced in failure messages.
 *   <li>A rule that <em>throws</em> on rejection (phase-1 / phase-2 via {@code
 *       ValidationException}) uses {@link #expectThrows}; a rule that returns a boolean verdict (a
 *       header verifier returning {@code false}) uses {@link #expectReject}.
 *   <li>To pin a vector to a stock cardano-node's verdict (so bean's reject set is the node's, not
 *       our opinion) see HE-D6 (differential pinning).
 * </ul>
 *
 * <p>The harness is intentionally dependency-light (pure JUnit assertions, no fixtures) so any
 * module's test source set can drive it.
 */
public final class RejectCorpus {

  private RejectCorpus() {}

  /** A validator call expected to reject the (invalid) input by throwing. */
  @FunctionalInterface
  public interface ThrowingAction {
    void run() throws Exception;
  }

  /**
   * Assert that {@code action} rejects by throwing {@code expected} (or a subclass) whose message
   * contains {@code reasonSubstring} (case-insensitive; pass {@code ""} to match any reason). The
   * vector name is included in every failure message. Returns the thrown exception so a caller can
   * make further assertions (e.g. on a structured error).
   *
   * <p>An <em>accepted</em> input — the action returning normally — fails the vector as a fail-open
   * enforcement gap, which is exactly what this corpus exists to catch.
   */
  public static <T extends Throwable> T expectThrows(
      String vector, Class<T> expected, String reasonSubstring, ThrowingAction action) {
    try {
      action.run();
    } catch (Throwable thrown) {
      if (!expected.isInstance(thrown)) {
        fail(
            "reject vector ["
                + vector
                + "]: expected "
                + expected.getSimpleName()
                + " but got "
                + thrown.getClass().getName()
                + ": "
                + thrown.getMessage());
      }
      String message = thrown.getMessage() == null ? "" : thrown.getMessage();
      if (!reasonSubstring.isEmpty()
          && !message.toLowerCase().contains(reasonSubstring.toLowerCase())) {
        fail(
            "reject vector ["
                + vector
                + "]: "
                + expected.getSimpleName()
                + " thrown but reason \""
                + message
                + "\" does not contain \""
                + reasonSubstring
                + "\"");
      }
      return expected.cast(thrown);
    }
    fail(
        "reject vector ["
            + vector
            + "]: expected rejection ("
            + expected.getSimpleName()
            + ") but the input was ACCEPTED — a fail-open enforcement gap");
    throw new AssertionError("unreachable");
  }

  /**
   * Assert that a boolean acceptance check <em>rejects</em> the invalid input, i.e. returns {@code
   * false}. Use for verifiers like {@code HeaderValidator.verify(...)} that return a boolean
   * verdict rather than throwing.
   */
  public static void expectReject(String vector, BooleanSupplier acceptCheck) {
    assertFalse(
        acceptCheck.getAsBoolean(),
        "reject vector ["
            + vector
            + "]: invalid input was ACCEPTED (verify returned true) — a fail-open enforcement gap");
  }
}
