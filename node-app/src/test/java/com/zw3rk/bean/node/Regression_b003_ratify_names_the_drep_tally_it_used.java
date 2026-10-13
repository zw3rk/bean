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

import static com.zw3rk.bean.node.RcaRatifyFixtures.ADA;
import static com.zw3rk.bean.node.RcaRatifyFixtures.CC_HOT;
import static com.zw3rk.bean.node.RcaRatifyFixtures.DEPOSIT;
import static com.zw3rk.bean.node.RcaRatifyFixtures.DREP_A;
import static com.zw3rk.bean.node.RcaRatifyFixtures.RETURN_CRED;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_COMMITTEE_HOT_KEY;
import static com.zw3rk.bean.node.RcaRatifyFixtures.ROLE_DREP_KEY;
import static com.zw3rk.bean.node.RcaRatifyFixtures.WITHDRAWAL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Every boundary the recurring RATIFY monitor tallies says which DRep tally decided it, and a tally
 * without DRep expiries is a WARNING.
 *
 * <p>Upstream leaves a DRep out of both sides of the ratio when {@code reCurrentEpoch > drepExpiry}
 * (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ratify.hs:264-267}; the same lines in {@code
 * cardano-ledger-conway-1.22.1.0}), with the expiries and the epoch frozen in the pulser ({@code
 * Governance.hs:504-505}). The monitor does that when the pulser's governance state holds the
 * expiries ({@code RatifyMonitor.assemble}, the exact tally). A governance state that lost them (a
 * transaction the fold could not read, a checkpoint written without them, a from-genesis fold over
 * earlier eras) tallies with the conservative pair instead: nobody is expired and each Yes needs
 * its proof. That pair under-ratifies: on mainnet it enacted 2 of the network's 6 actions entering
 * epoch 645. It is an accepted resting state only when it is loud, and before this test nothing at
 * a boundary said which of the two tallies had been used.
 *
 * <p>The chain is that of {@code Regression_rca_ratify_expired_drep_is_outside_the_drep_ratio}
 * ({@code dRepActivity = 2}, treasury withdrawal threshold 67 %): DRep A holds 60 ADA and votes Yes
 * in epoch 3, DRep B holds 40 ADA, never votes and is expired after epoch 2. The exact tally leaves
 * B out and enacts the withdrawal entering epoch 5. In the first test a second block of epoch 2
 * anchors an Endorser Block whose closure holds a transaction the governance fold cannot read, so
 * the expiries stop being tracked there:
 *
 * <ul>
 *   <li>the boundary into 1 consumes the empty pulser of the Conway entry: nothing to tally;
 *   <li>the boundaries into 2 and 3 tally the pulsers frozen entering 1 and 2, from before the
 *       unreadable transaction: exact;
 *   <li>the boundaries into 4 and 5 tally the pulsers frozen entering 3 and 4: fallback. B's 40 ADA
 *       stay in the total, A's Yes is 60 %, and the withdrawal the exact tally enacts is not.
 * </ul>
 *
 * <p>The unreadable transaction is a closure entry and not a transaction of a ranking block. The
 * closure fold reads each entry with the governance reader and counts the one it cannot read
 * ({@code GovernanceTracker.collectClosure}); that holds whatever the block decoder does with a
 * ranking block that carries such a transaction, so the fixture does not depend on it. It is also
 * the source that loses the expiries in the middle of one fold, which the second bullet needs: a
 * checkpoint written without them and a from-genesis fold over earlier eras have none from their
 * first block, and no boundary of such a fold is exact.
 */
final class Regression_b003_ratify_names_the_drep_tally_it_used {

  private static final byte[] INFO = RcaRatifyFixtures.infoTx();
  private static final byte[] WITHDRAW = RcaRatifyFixtures.treasuryWithdrawalTx();
  private static final Governance.GovActionId PW = RcaRatifyFixtures.id(WITHDRAW, 0);

  /**
   * A transaction body whose {@code voting_procedures} (key 19) is an integer, as an Endorser Block
   * closure entry (a bare body, as bean's own forge writes one). The governance fold cannot read
   * its votes, counts it as dropped and stops tracking the DRep expiries.
   */
  private static final byte[] UNREADABLE =
      Ws58ChainFixtures.txBody(1).writeUInt(19).writeUInt(0).toByteArray();

  /** What one fold printed, and what the return account holds at the end of it. */
  private record Folded(String out, String err, long returned) {}

  /**
   * The chain up to and including the first block of epoch 5. With {@code epochTwoClosure}, a
   * second block of epoch 2 anchors an Endorser Block whose closure is those entries.
   */
  private static Folded fold(Path dir, byte[]... epochTwoClosure) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream savedOut = System.out;
    PrintStream savedErr = System.err;
    long returned;
    try {
      // The node's logger writes WARNING and ERROR to System.err and INFO to System.out, resolved
      // per call (BeanConsoleLogger), so redirecting both is the project's idiom for reading a
      // log line (Regression_ratify_gap_is_loud).
      System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
      System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
      Ws56GenesisChainFixtures.Node node =
          RcaRatifyFixtures.boot(
              dir,
              RcaRatifyFixtures.sigmaWithDRepStake(60 * ADA, 40 * ADA),
              RcaRatifyFixtures.conwayGenesis(),
              RcaRatifyFixtures.shelleyGenesis(10));
      RcaRatifyFixtures.Chain chain =
          new RcaRatifyFixtures.Chain(node.sink())
              .block(0, RcaRatifyFixtures.committeeAndTwoDRepsTx(), INFO)
              .block(1)
              .block(2);
      if (epochTwoClosure.length > 0) {
        // Not on the block that opens epoch 2: a closure is folded in the epoch of the block's
        // parent, before the tick, so there it would be folded in epoch 1 and the pulser frozen
        // entering 2 would already hold no expiry.
        chain.blockAnchoring(2, List.of(epochTwoClosure));
      }
      chain
          .block(
              3,
              WITHDRAW,
              RcaRatifyFixtures.yesVoteTx(ROLE_COMMITTEE_HOT_KEY, CC_HOT, PW),
              RcaRatifyFixtures.yesVoteTx(ROLE_DREP_KEY, DREP_A, PW))
          .block(4)
          .block(5);
      returned = node.sigma().ledgerState().rewardBalanceOf(RETURN_CRED);
    } finally {
      System.setOut(savedOut);
      System.setErr(savedErr);
    }
    return new Folded(
        out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8), returned);
  }

  /** The start of the line the operator greps: the boundary and the tally that decided it. */
  private static String tallyLine(long epoch, String tally) {
    return "RATIFY-monitor epoch " + epoch + ": DRep tally " + tally;
  }

  private static int count(String log, String needle) {
    int n = 0;
    for (String line : log.split("\n")) {
      if (line.contains(needle)) {
        n++;
      }
    }
    return n;
  }

  @Test
  void aBoundaryTalliedWithoutDRepExpiriesIsAWarning(@TempDir Path dir) {
    Folded f = fold(dir, UNREADABLE);

    assertTrue(
        f.err().contains("DRep expiries are no longer tracked"),
        "fixture: the unreadable transaction of epoch 2 stopped the expiry tracking:\n" + f.err());
    assertEquals(
        0L,
        f.returned(),
        "fixture: the fallback decided the boundary into 5 (B's 40 ADA stay in the total, A's Yes"
            + " is 60 % of it, below 67 %): the withdrawal the exact tally enacts is not enacted");
    assertTrue(
        f.err().contains(tallyLine(4, "FALLBACK")),
        "the boundary into 4 tallied the pulser frozen entering 3, which holds no DRep expiry: a"
            + " WARNING must say so:\n"
            + f.err());
    assertTrue(
        f.err().contains(tallyLine(5, "FALLBACK")),
        "and so must the boundary into 5, the one that under-ratifies:\n" + f.err());
    assertEquals(
        2,
        count(f.err(), "DRep tally FALLBACK"),
        "one WARNING per boundary the fallback decided, none for the boundaries before it:\n"
            + f.err());
    assertTrue(
        f.out().contains(tallyLine(2, "exact")) && f.out().contains(tallyLine(3, "exact")),
        "the pulsers frozen before the unreadable transaction still hold their expiries, and the"
            + " boundaries that tally them say exact:\n"
            + f.out());
  }

  @Test
  void everyTalliedBoundaryNamesItsTally(@TempDir Path dir) {
    Folded f = fold(dir);

    assertTrue(
        f.out().contains(tallyLine(1, "none")),
        "the boundary into 1 consumes the empty pulser of the Conway entry: no proposal, no"
            + " tally:\n"
            + f.out());
    for (long epoch = 2; epoch <= 5; epoch++) {
      assertTrue(
          f.out().contains(tallyLine(epoch, "exact")),
          "the boundary into " + epoch + " tallies a pulser that holds its expiries:\n" + f.out());
    }
    assertEquals(
        5,
        count(f.out(), ": DRep tally ") + count(f.err(), ": DRep tally "),
        "one line per boundary:\n" + f.out() + f.err());
  }

  /** The valid neighbour: a tally with its expiries enacts as the network does and never warns. */
  @Test
  void aTallyWithItsExpiriesDoesNotWarn(@TempDir Path dir) {
    Folded f = fold(dir);

    assertEquals(
        DEPOSIT + WITHDRAWAL,
        f.returned(),
        "B is expired and out of the ratio (Ratify.hs:267), A's Yes is 60 of 60: the withdrawal"
            + " enacts entering epoch 5");
    assertFalse(
        f.err().contains("FALLBACK"),
        "no boundary of this chain was decided by the fallback:\n" + f.err());
  }

  /**
   * The first boundary of a snapshot boot is not tallied here: its outcome is the snapshot's own
   * {@code RatifyState} ({@code RatifyMonitor.seedSnapshotOutcome}). The line says so, and it is
   * not a WARNING whatever the governance state holds.
   */
  @Test
  void theBoundaryTheSnapshotAnswersIsNamedSnapshot() {
    EpochSchedule epochs = new EpochSchedule(100, 0, 0, 100);
    RatifyMonitor monitor =
        RatifyMonitor.pointAware(
            epochs,
            1L, // the snapshot's epoch: the first monitored boundary is the one into 2
            GovRelation.ROOT,
            () -> GovState.EMPTY,
            () -> VoteDelegationState.EMPTY,
            cred -> 0L,
            Map::of,
            () -> new byte[0],
            epoch ->
                new Inputs(
                    new DRepStakeDistribution(Map.of()),
                    cred -> false,
                    List.of(),
                    0L,
                    new CommitteeState(List.of(), Ratio.ZERO, false, false),
                    id -> Long.MAX_VALUE,
                    GovernanceEnactment.UNBOUNDED_TREASURY),
            (epoch, pp) -> {},
            (point, outcome) -> {});
    monitor.seedSnapshotOutcome(
        2L,
        new RatifyLoop.Outcome(
            ConwayProtocolParams.pparams(), GovRelation.ROOT, List.of(), List.of()));

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    PrintStream savedOut = System.out;
    PrintStream savedErr = System.err;
    try {
      System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
      System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
      monitor.applyBlock(new LedgerPoint(epochs.firstSlotOf(2L) + 10, new byte[32]), new byte[0]);
    } finally {
      System.setOut(savedOut);
      System.setErr(savedErr);
    }

    assertEquals(0, monitor.skippedEnactments(), "fixture: the boundary did not throw");
    assertTrue(
        out.toString(StandardCharsets.UTF_8).contains(tallyLine(2, "snapshot")),
        "the boundary the snapshot answers says so:\n" + out.toString(StandardCharsets.UTF_8));
    assertFalse(
        err.toString(StandardCharsets.UTF_8).contains("DRep tally"),
        "and it is not a WARNING:\n" + err.toString(StandardCharsets.UTF_8));
  }
}
