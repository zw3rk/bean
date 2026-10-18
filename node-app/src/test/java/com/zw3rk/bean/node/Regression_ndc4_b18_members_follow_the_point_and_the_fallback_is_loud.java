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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.RatifyLoop;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-B18: the members half of the committee is read at the point being judged, like the hot keys
 * ({@code LiveCommittee#membersAt}); and a snapshot that falls back to the live committee says so
 * at WARNING.
 */
final class Regression_ndc4_b18_members_follow_the_point_and_the_fallback_is_loud {

  private static final Credential OLD_COLD = Credential.keyHash(filled(28, 0xC0));
  private static final Credential NEW_COLD = Credential.keyHash(filled(28, 0xE0));
  private static final GovActionId UPDATE = new GovActionId(filled(32, 0x32), 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) slot));
  }

  private static FullNodeMain.LiveCommittee boot() {
    return new FullNodeMain.LiveCommittee(Map.of(OLD_COLD, 10_000L), Ratio.of(1, 2), true);
  }

  /** An UpdateCommittee that removes OLD_COLD and seats NEW_COLD. */
  private static GovState updateCommittee() {
    Map<GovActionId, ProposalProcedure> tabled = new LinkedHashMap<>();
    tabled.put(
        UPDATE,
        new ProposalProcedure(
            100L,
            new byte[29],
            new GovAction.UpdateCommittee(
                Optional.empty(),
                List.of(OLD_COLD),
                List.of(new Governance.CommitteeMember(NEW_COLD, 10_000L)),
                new Governance.UnitInterval(BigInteger.TWO, BigInteger.valueOf(3))),
            Optional.empty()));
    return GovState.seeded(tabled, Map.of());
  }

  private static RatifyLoop.Outcome enactsTheUpdate() {
    return new RatifyLoop.Outcome(new byte[0], GovRelation.ROOT, List.of(UPDATE), List.of());
  }

  // ---- members at a point -----------------------------------------------------------------------

  /**
   * (+)/(-) The boundary at slot 1000 seats NEW_COLD: a point before the block that folded it still
   * has OLD_COLD, a point from it on has NEW_COLD. Before this, both read the live NEW_COLD.
   */
  @Test
  void theMembersAtAPointBeforeTheAdoptingBlockAreTheOldOnes() {
    FullNodeMain.LiveCommittee committee = boot();
    committee.adoptingAt(1_000);
    committee.adopt(updateCommittee(), enactsTheUpdate());

    assertEquals(Map.of(NEW_COLD, 10_000L), committee.members(), "live: the new members");
    assertEquals(Map.of(OLD_COLD, 10_000L), committee.membersAt(point(999)).orElseThrow());
    assertEquals(Map.of(NEW_COLD, 10_000L), committee.membersAt(point(1_000)).orElseThrow());
    assertEquals(Map.of(NEW_COLD, 10_000L), committee.membersAt(point(2_000)).orElseThrow());
  }

  /** (+) With no declared adopting block no history is kept: every point reads the live members. */
  @Test
  void withoutADeclaredAdoptingBlockEveryPointReadsTheLiveMembers() {
    FullNodeMain.LiveCommittee committee = boot();
    committee.adopt(updateCommittee(), enactsTheUpdate());

    assertEquals(Map.of(NEW_COLD, 10_000L), committee.membersAt(point(1)).orElseThrow());
  }

  /** (+) An outcome that changes nothing leaves no history entry. */
  @Test
  void anOutcomeThatChangesNothingKeepsTheMembersAtEveryPoint() {
    FullNodeMain.LiveCommittee committee = boot();
    committee.adoptingAt(1_000);
    committee.adopt(
        GovState.EMPTY,
        new RatifyLoop.Outcome(new byte[0], GovRelation.ROOT, List.of(), List.of()));

    assertEquals(Map.of(OLD_COLD, 10_000L), committee.membersAt(point(999)).orElseThrow());
    assertEquals(Map.of(OLD_COLD, 10_000L), committee.membersAt(point(1_001)).orElseThrow());
  }

  /** (-) A restored committee forgets the adoptions of the state it replaces. */
  @Test
  void aRestoredCommitteeKeepsNoHistoryOfTheStateItReplaces() {
    FullNodeMain.LiveCommittee committee = boot();
    committee.adoptingAt(1_000);
    committee.adopt(updateCommittee(), enactsTheUpdate());

    committee.restore(boot().membership());

    assertEquals(Map.of(OLD_COLD, 10_000L), committee.membersAt(point(999)).orElseThrow());
    assertEquals(Map.of(OLD_COLD, 10_000L), committee.membersAt(point(2_000)).orElseThrow());
  }

  // ---- the fallback is loud ---------------------------------------------------------------------

  /**
   * (-) When no consistent parent pair is found the snapshot carries the FALLBACK posture (fix4; it
   * was the live committee), counted, and logged at WARNING (it was DEBUG, which is silent in
   * production). The node's {@code System.Logger} backend writes WARNING and above to {@code
   * System.err}, which is captured here (the project's idiom, see {@code
   * Regression_ws57_l2c_no_pin_logs_loudly}).
   */
  @Test
  void theLiveFallbackIsCountedAndLoggedAtWarning() {
    ConstitutionalCommitteeState live =
        ConstitutionalCommitteeState.of(Map.of(), Map.of(OLD_COLD, 1L));
    CommitteeStateSource source = CommitteeStateSource.of(() -> live, p -> Optional.empty());
    CertStateSource inner = (credentials, pools) -> CertState.EMPTY;

    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    CertState state;
    try {
      System.setErr(new PrintStream(errBuf, true));
      state = source.decorateAtParent(inner, () -> point(15)).snapshot(List.of(), List.of());
    } finally {
      System.setErr(savedErr);
    }

    assertEquals(
        ConstitutionalCommitteeState.FALLBACK,
        state.committee(),
        "NDC-B18 fix4: the miss yields the FALLBACK posture, not the live committee");
    assertEquals(1, source.fallbackCount());
    assertTrue(
        errBuf.toString().contains("committee view not retained"),
        "the fallback is logged at WARNING:\n" + errBuf);
  }

  /** (+) A consistent pair is not a fallback. */
  @Test
  void aRetainedPointIsNotAFallback() {
    ConstitutionalCommitteeState atPoint =
        ConstitutionalCommitteeState.of(Map.of(), Map.of(NEW_COLD, 1L));
    CommitteeStateSource source =
        CommitteeStateSource.of(
            () -> ConstitutionalCommitteeState.UNKNOWN, p -> Optional.of(atPoint));
    CertStateSource inner = (credentials, pools) -> CertState.EMPTY;

    CertState state =
        source.decorateAtParent(inner, () -> point(15)).snapshot(List.of(), List.of());

    assertEquals(atPoint, state.committee());
    assertEquals(0, source.fallbackCount());
  }
}
