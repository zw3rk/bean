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
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.ledger.conway.Phase2Validator;
import java.util.HashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Regression for finding <b>A4</b> of the 2026-09-08 full-codebase adversarial review: {@code
 * BlockValidator.forkFor} produced an isolated candidate validator that had silently lost the
 * enacted protocol major.
 *
 * <p><b>The defect.</b> {@code forkFor} copies the enforcement flags, the slot-time source, the
 * reward/governance/certificate state and the candidate protocol parameters, but never carried
 * {@code enactedProtocolMajor}. The fork therefore fell back to {@link
 * Phase2Validator#DEFAULT_PROTOCOL_MAJOR}. That value is consumed by ledger and script validation —
 * builtin and language availability are gated on it — so this is a semantic difference in what the
 * candidate is validated against, not merely missing telemetry. In enforce mode it can change
 * admission; in monitor mode it changes the reported verdict.
 *
 * <p><b>Why a snapshot and not the supplier.</b> The live source is read per block precisely
 * because a hard fork enacts at an epoch boundary, so handing an isolated fork a supplier that
 * keeps tracking the live tip would validate a competing branch against a protocol version the
 * branch has not reached. The fork captures the value at fork time, the same way it captures the
 * candidate protocol parameters, and a candidate that enacts a new major within itself re-arms the
 * fork explicitly.
 */
final class Regression_a4_fork_loses_enacted_protocol_major {

  /** A major that is deliberately NOT the compiled default, so a fallback is visible. */
  private static final int NON_DEFAULT_MAJOR = Phase2Validator.DEFAULT_PROTOCOL_MAJOR - 1;

  private static BlockValidator live() {
    return new BlockValidator(new HashMap<>(), null, -1, true);
  }

  @Test
  void theForkInheritsTheEnactedProtocolMajor() {
    BlockValidator v = live();
    v.setEnactedProtocolMajor(() -> NON_DEFAULT_MAJOR);
    assertEquals(NON_DEFAULT_MAJOR, v.enactedProtocolMajorOrDefault(), "precondition: live is set");

    BlockValidator fork = v.forkFor(new HashMap<>(), null, null, null);

    assertEquals(
        NON_DEFAULT_MAJOR,
        fork.enactedProtocolMajorOrDefault(),
        "the isolated candidate validator must validate under the SAME enacted major as the live "
            + "one it was forked from, not the compiled-in default");
    assertNotEquals(
        Phase2Validator.DEFAULT_PROTOCOL_MAJOR,
        fork.enactedProtocolMajorOrDefault(),
        "guard: the assertion above would be vacuous if the fixture used the default");
  }

  @Test
  void theForkSnapshotsTheMajorRatherThanTrackingTheLiveSource() {
    // The fork is an ISOLATED view of a competing branch. If it kept reading the live supplier, a
    // hard fork enacting on the live tip mid-validation would retroactively change the rules the
    // candidate is being judged under.
    AtomicInteger liveMajor = new AtomicInteger(NON_DEFAULT_MAJOR);
    BlockValidator v = live();
    v.setEnactedProtocolMajor(liveMajor::get);

    BlockValidator fork = v.forkFor(new HashMap<>(), null, null, null);
    liveMajor.set(Phase2Validator.DEFAULT_PROTOCOL_MAJOR); // the live tip enacts, mid-validation

    assertEquals(
        NON_DEFAULT_MAJOR,
        fork.enactedProtocolMajorOrDefault(),
        "the fork keeps the major it was created with; the live tip moving must not reach it");
    assertEquals(
        Phase2Validator.DEFAULT_PROTOCOL_MAJOR,
        v.enactedProtocolMajorOrDefault(),
        "and the live validator does follow its source, exactly as before");
  }

  @Test
  void aCandidateThatEnactsWithinItselfCanReArmTheFork() {
    // Coherent advance across an enactment inside the candidate: the caller re-arms the fork, and
    // the live validator is unaffected by that.
    BlockValidator v = live();
    v.setEnactedProtocolMajor(() -> NON_DEFAULT_MAJOR);
    BlockValidator fork = v.forkFor(new HashMap<>(), null, null, null);

    fork.setEnactedProtocolMajor(() -> Phase2Validator.DEFAULT_PROTOCOL_MAJOR);

    assertEquals(Phase2Validator.DEFAULT_PROTOCOL_MAJOR, fork.enactedProtocolMajorOrDefault());
    assertEquals(
        NON_DEFAULT_MAJOR, v.enactedProtocolMajorOrDefault(), "the live validator is untouched");
  }

  @Test
  void anUnwiredValidatorStillForksToTheCompiledDefault() {
    // POSITIVE control: paths that never wire a source keep the historical behaviour exactly.
    BlockValidator v = live();
    BlockValidator fork = v.forkFor(new HashMap<>(), null, null, null);
    assertEquals(Phase2Validator.DEFAULT_PROTOCOL_MAJOR, fork.enactedProtocolMajorOrDefault());
  }
}
