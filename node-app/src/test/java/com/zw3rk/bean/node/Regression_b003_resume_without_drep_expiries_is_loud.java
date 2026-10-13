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

import static com.zw3rk.bean.node.Ws39SettledFixtures.filled;
import static com.zw3rk.bean.node.Ws39SettledFixtures.hashFor;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * A TRUST resume from a governance checkpoint that holds no DRep expiry says so, as a WARNING.
 *
 * <p>RATIFY leaves a DRep out of the ratio when {@code reCurrentEpoch > drepExpiry} (cardano-ledger
 * {@code a8202cd7f3}, {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:264-267};
 * the same lines in {@code cardano-ledger-conway-1.22.1.0}). A governance fold that lost a
 * transaction stops tracking the expiries, and its format-4 checkpoint stores "none". The boot gate
 * refuses formats 1 to 3 and resumes this one, so the resumed node tallies every later boundary
 * with the conservative pair (nobody expired, each Yes proven), which under-ratifies. Before this
 * test the resume said nothing: on a production boot the line before it even reports the expiries
 * of the snapshot seed, which the resumed tracker does not take.
 */
final class Regression_b003_resume_without_drep_expiries_is_loud {

  private static final long SETTLED_SLOT = 4_242L;
  private static final LedgerPoint SETTLED = new LedgerPoint(SETTLED_SLOT, hashFor(7));
  private static final Credential DREP = Credential.keyHash(filled(28, 0xD0));

  /** What a boot printed, and the governance tracker it built. */
  private record Booted(String out, String err, GovernanceTracker tracker) {}

  /**
   * The TRUST arm of {@code buildGovernance}, resuming a checkpoint whose governance is {@code
   * gov}.
   */
  private static Booted resume(GovState gov) {
    LedgerCheckpointResume.Validated validated =
        new LedgerCheckpointResume.Validated(
            new LedgerCheckpoint(
                Point.at(SETTLED.slot(), SETTLED.hash()),
                new byte[] {0}, // sigma: this arm does not read it
                GovStateCheckpointCodec.encode(gov, VoteDelegationState.EMPTY)),
            SETTLED);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream savedOut = System.out;
    PrintStream savedErr = System.err;
    GovernanceTracker tracker;
    try {
      // WARNING and ERROR go to System.err, INFO to System.out (BeanConsoleLogger).
      System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
      System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
      tracker =
          GovernanceBoot.buildGovernance(
                  null,
                  null,
                  "preview",
                  SETTLED,
                  true, // the TRUST resume
                  new Ws56GenesisChainFixtures.InertUtxo(),
                  Optional.of(validated),
                  null,
                  null,
                  () -> 0L,
                  Optional.empty(),
                  Optional.empty(),
                  (epoch, pp) -> {},
                  Optional.of(Map.of()))
              .governanceTracker();
    } finally {
      System.setOut(savedOut);
      System.setErr(savedErr);
    }
    return new Booted(
        out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8), tracker);
  }

  /** The words of the WARNING the operator greps. */
  private static final String NO_EXPIRY = "holds NO DRep expiry";

  @Test
  void aResumeWithoutDRepExpiriesWarns() {
    Booted b = resume(GovState.EMPTY); // tracks no expiry: what a fold that lost a tx checkpoints

    assertFalse(
        b.tracker().govState().drepActivity().tracked(),
        "fixture: the resumed governance state tracks no DRep expiry");
    assertTrue(
        b.err().contains(NO_EXPIRY) && b.err().contains("slot " + SETTLED_SLOT),
        "the resume must WARN that the checkpoint at slot "
            + SETTLED_SLOT
            + " holds no DRep expiry, so the tally it leads to is not a surprise:\n"
            + b.err());
    assertTrue(
        b.err().contains("UNDER-RATIFY"),
        "and name the consequence, so the line is actionable:\n" + b.err());
  }

  @Test
  void aResumeWithItsExpiriesNamesTheirCount() {
    Booted b = resume(GovState.EMPTY.withDRepActivity(DRepActivity.of(Map.of(DREP, 650L), 3L)));

    assertTrue(
        b.out()
            .contains(
                "DRep expiries resumed from the checkpoint: 1 registered DReps, 3 dormant"
                    + " epoch(s)"),
        "the resume says what it took from the checkpoint, as the snapshot seed does:\n" + b.out());
  }

  /** The valid neighbour: a checkpoint with its expiries resumes them and does not warn. */
  @Test
  void aResumeWithItsExpiriesDoesNotWarn() {
    Booted b = resume(GovState.EMPTY.withDRepActivity(DRepActivity.of(Map.of(DREP, 650L), 3L)));

    assertEquals(
        OptionalLong.of(650L),
        b.tracker().govState().drepActivity().expiryOf(DREP),
        "the resumed tracker holds the checkpoint's expiry");
    assertEquals(3L, b.tracker().govState().drepActivity().numDormantEpochs());
    assertFalse(b.err().contains(NO_EXPIRY), "nothing to warn about:\n" + b.err());
  }
}
