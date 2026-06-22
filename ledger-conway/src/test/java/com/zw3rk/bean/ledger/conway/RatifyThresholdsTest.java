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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.DRepVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.PoolVotingThresholds;
import com.zw3rk.bean.ledger.conway.RatifyThresholds.VotingThreshold;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Per-action threshold selection + accept semantics, ported verbatim from upstream {@code
 * votingDRepThresholdInternal}/{@code votingStakePoolThresholdInternal}/{@code
 * votingCommitteeThresholdInternal} (cardano-ledger {@code Conway/Governance/Internal.hs}) and the
 * {@code dRepAccepted}/{@code spoAccepted}/{@code committeeAccepted} accept rule ({@code
 * Conway/Rules/Ratify.hs}).
 */
final class RatifyThresholdsTest {

  // Distinct thresholds so a test can tell which field was selected.
  private static DRepVotingThresholds dvt() {
    return new DRepVotingThresholds(
        Ratio.of(1, 100), // motionNoConfidence
        Ratio.of(2, 100), // committeeNormal
        Ratio.of(3, 100), // committeeNoConfidence
        Ratio.of(4, 100), // updateConstitution
        Ratio.of(5, 100), // hardForkInitiation
        Ratio.of(6, 100), // ppNetworkGroup
        Ratio.of(7, 100), // ppEconomicGroup
        Ratio.of(8, 100), // ppTechnicalGroup
        Ratio.of(9, 100), // ppGovGroup
        Ratio.of(10, 100)); // treasuryWithdrawal
  }

  private static PoolVotingThresholds pvt() {
    return new PoolVotingThresholds(
        Ratio.of(11, 100), // motionNoConfidence
        Ratio.of(12, 100), // committeeNormal
        Ratio.of(13, 100), // committeeNoConfidence
        Ratio.of(14, 100), // hardForkInitiation
        Ratio.of(15, 100)); // ppSecurityGroup
  }

  private static VotingThreshold required(int num, int den) {
    return new VotingThreshold.WithThreshold(Ratio.of(num, den));
  }

  private static byte[] ppu(int... keys) {
    CborWriter w = new CborWriter().writeMapHeader(keys.length);
    for (int k : keys) {
      w.writeUInt(k).writeUInt(1);
    }
    return w.toByteArray();
  }

  private static GovAction paramChange(byte[] update) {
    return new GovAction.ParameterChange(Optional.empty(), update, Optional.empty());
  }

  // ---- accept semantics -----------------------------------------------------------------------

  @Test
  void acceptSemantics() {
    assertTrue(RatifyThresholds.accepts(required(2, 10), Ratio.of(3, 10))); // 0.3 >= 0.2
    assertTrue(RatifyThresholds.accepts(required(2, 10), Ratio.of(2, 10))); // boundary: >=
    assertFalse(RatifyThresholds.accepts(required(3, 10), Ratio.of(2, 10))); // 0.2 < 0.3
    assertTrue(RatifyThresholds.accepts(new VotingThreshold.NoVotingAllowed(), Ratio.ZERO));
    assertFalse(RatifyThresholds.accepts(new VotingThreshold.NoVotingThreshold(), Ratio.ONE));
  }

  // ---- DRep threshold selection ---------------------------------------------------------------

  @Test
  void dRepThresholdsPerAction() {
    DRepVotingThresholds t = dvt();
    assertEquals(
        required(1, 100),
        RatifyThresholds.dRepThreshold(new GovAction.NoConfidence(Optional.empty()), t, true));
    assertEquals(
        required(5, 100),
        RatifyThresholds.dRepThreshold(
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0)),
            t,
            true));
    assertEquals(
        required(10, 100),
        RatifyThresholds.dRepThreshold(new GovAction.TreasuryWithdrawals(), t, true));
    assertEquals(
        required(4, 100),
        RatifyThresholds.dRepThreshold(new GovAction.NewConstitution(Optional.empty()), t, true));
    // UpdateCommittee: committeeNormal when a committee is elected, else committeeNoConfidence.
    assertEquals(
        required(2, 100),
        RatifyThresholds.dRepThreshold(new GovAction.UpdateCommittee(Optional.empty()), t, true));
    assertEquals(
        required(3, 100),
        RatifyThresholds.dRepThreshold(new GovAction.UpdateCommittee(Optional.empty()), t, false));
    assertEquals(
        new VotingThreshold.NoVotingThreshold(),
        RatifyThresholds.dRepThreshold(new GovAction.InfoAction(), t, true));
  }

  @Test
  void dRepParameterChangeTakesMaxOverGroups() {
    // keys 18 (Technical = 8/100) + 10 (Economic = 7/100) → max = 8/100.
    assertEquals(
        required(8, 100), RatifyThresholds.dRepThreshold(paramChange(ppu(18, 10)), dvt(), true));
    // keys 3 (Network = 6/100) + 26 (Governance = 9/100) → max = 9/100.
    assertEquals(
        required(9, 100), RatifyThresholds.dRepThreshold(paramChange(ppu(3, 26)), dvt(), true));
  }

  // ---- SPO threshold selection ----------------------------------------------------------------

  @Test
  void spoThresholdsPerAction() {
    PoolVotingThresholds t = pvt();
    assertEquals(
        required(11, 100),
        RatifyThresholds.spoThreshold(new GovAction.NoConfidence(Optional.empty()), t, true));
    assertEquals(
        required(14, 100),
        RatifyThresholds.spoThreshold(
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0)),
            t,
            true));
    assertEquals(
        required(12, 100),
        RatifyThresholds.spoThreshold(new GovAction.UpdateCommittee(Optional.empty()), t, true));
    assertEquals(
        required(13, 100),
        RatifyThresholds.spoThreshold(new GovAction.UpdateCommittee(Optional.empty()), t, false));
    // SPOs do not vote on NewConstitution / TreasuryWithdrawals.
    assertEquals(
        new VotingThreshold.NoVotingAllowed(),
        RatifyThresholds.spoThreshold(new GovAction.NewConstitution(Optional.empty()), t, true));
    assertEquals(
        new VotingThreshold.NoVotingAllowed(),
        RatifyThresholds.spoThreshold(new GovAction.TreasuryWithdrawals(), t, true));
    assertEquals(
        new VotingThreshold.NoVotingThreshold(),
        RatifyThresholds.spoThreshold(new GovAction.InfoAction(), t, true));
  }

  @Test
  void spoParameterChangeVotesOnlyIfSecurityTouched() {
    // key 0 (security) → SPOs vote with ppSecurityGroup; keys 5+18 (no security) → NoVotingAllowed.
    assertEquals(
        required(15, 100), RatifyThresholds.spoThreshold(paramChange(ppu(0, 5)), pvt(), true));
    assertEquals(
        new VotingThreshold.NoVotingAllowed(),
        RatifyThresholds.spoThreshold(paramChange(ppu(5, 18)), pvt(), true));
  }

  // ---- bootstrap phase (CIP-1694, protocol major 9) -------------------------------------------

  @Test
  void dRepThresholdsResetToZeroInBootstrap() {
    DRepVotingThresholds t = dvt(); // non-zero post-bootstrap thresholds
    // Every action a DRep would vote on has its threshold reset to the all-zero default in
    // bootstrap (upstream `def`), so the DRep gate auto-passes (any accepted-ratio ≥ 0).
    assertEquals(
        required(0, 1),
        RatifyThresholds.dRepThreshold(
            new GovAction.NoConfidence(Optional.empty()), t, true, true));
    assertEquals(
        required(0, 1),
        RatifyThresholds.dRepThreshold(
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0)),
            t,
            true,
            true));
    // A ParameterChange that touches non-zero post-bootstrap groups (network 3 + governance 26)
    // still folds to a zero threshold in bootstrap.
    assertEquals(
        required(0, 1), RatifyThresholds.dRepThreshold(paramChange(ppu(3, 26)), t, true, true));
    // InfoAction can never pass — even in bootstrap (it has no DRep voting threshold at all).
    assertEquals(
        new VotingThreshold.NoVotingThreshold(),
        RatifyThresholds.dRepThreshold(new GovAction.InfoAction(), t, true, true));
    // Post-bootstrap (bootstrap=false) keeps the configured thresholds.
    assertEquals(
        required(9, 100), RatifyThresholds.dRepThreshold(paramChange(ppu(3, 26)), t, true, false));
  }

  @Test
  void committeeBypassesMinSizeGateInBootstrap() {
    Ratio quorum = Ratio.of(1, 2);
    // Post-bootstrap: an unhealthy (below-min-size) committee cannot pass a ParameterChange.
    assertEquals(
        new VotingThreshold.NoVotingThreshold(),
        RatifyThresholds.committeeThreshold(paramChange(ppu(5)), quorum, false, false));
    // Bootstrap: the min-size gate is bypassed → the committee votes with its quorum threshold.
    assertEquals(
        required(1, 2),
        RatifyThresholds.committeeThreshold(paramChange(ppu(5)), quorum, false, true));
  }

  // ---- decode thresholds from the served PParams positional array -----------------------------

  private static void unitInterval(CborWriter w, int num, int den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  @Test
  void decodesVotingThresholdsFromPParamsArray() {
    // A 31-field PParams array: idx 22 = pool_voting_thresholds (5), idx 23 =
    // drep_voting_thresholds
    // (10); all other fields are dummy uints, except idx 12 = protocolVersion [10,0].
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 22; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
      } else {
        w.writeUInt(i);
      }
    }
    // idx 22: pool_voting_thresholds — 5 unit_intervals 1/100..5/100 (CDDL order).
    w.writeArrayHeader(5);
    for (int k = 1; k <= 5; k++) {
      unitInterval(w, k, 100);
    }
    // idx 23: drep_voting_thresholds — 10 unit_intervals 11/100..20/100 (CDDL order).
    w.writeArrayHeader(10);
    for (int k = 11; k <= 20; k++) {
      unitInterval(w, k, 100);
    }
    for (int i = 24; i < 31; i++) {
      w.writeUInt(i);
    }

    RatifyThresholds.VotingThresholdsView v = RatifyThresholds.decode(w.toByteArray());
    PoolVotingThresholds p = v.pool();
    assertEquals(0, p.motionNoConfidence().compareTo(Ratio.of(1, 100)));
    assertEquals(0, p.committeeNormal().compareTo(Ratio.of(2, 100)));
    assertEquals(0, p.committeeNoConfidence().compareTo(Ratio.of(3, 100)));
    assertEquals(0, p.hardForkInitiation().compareTo(Ratio.of(4, 100)));
    assertEquals(0, p.ppSecurityGroup().compareTo(Ratio.of(5, 100)));
    DRepVotingThresholds d = v.dRep();
    assertEquals(0, d.motionNoConfidence().compareTo(Ratio.of(11, 100)));
    assertEquals(0, d.committeeNormal().compareTo(Ratio.of(12, 100)));
    assertEquals(0, d.committeeNoConfidence().compareTo(Ratio.of(13, 100)));
    assertEquals(0, d.updateConstitution().compareTo(Ratio.of(14, 100)));
    assertEquals(0, d.hardForkInitiation().compareTo(Ratio.of(15, 100)));
    assertEquals(0, d.ppNetworkGroup().compareTo(Ratio.of(16, 100)));
    assertEquals(0, d.ppEconomicGroup().compareTo(Ratio.of(17, 100)));
    assertEquals(0, d.ppTechnicalGroup().compareTo(Ratio.of(18, 100)));
    assertEquals(0, d.ppGovGroup().compareTo(Ratio.of(19, 100)));
    assertEquals(0, d.treasuryWithdrawal().compareTo(Ratio.of(20, 100)));
  }

  // ---- committee threshold selection ----------------------------------------------------------

  @Test
  void committeeThresholdsPerAction() {
    Ratio cc = Ratio.of(2, 3);
    // The committee does not vote on NoConfidence / UpdateCommittee (they concern the committee).
    assertEquals(
        new VotingThreshold.NoVotingAllowed(),
        RatifyThresholds.committeeThreshold(
            new GovAction.NoConfidence(Optional.empty()), cc, true));
    assertEquals(
        new VotingThreshold.NoVotingAllowed(),
        RatifyThresholds.committeeThreshold(
            new GovAction.UpdateCommittee(Optional.empty()), cc, true));
    // For the rest, the committee votes with its quorum when the committee is healthy…
    assertEquals(
        new VotingThreshold.WithThreshold(cc),
        RatifyThresholds.committeeThreshold(
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0)),
            cc,
            true));
    // …and the action cannot pass the committee gate when there is no healthy committee.
    assertEquals(
        new VotingThreshold.NoVotingThreshold(),
        RatifyThresholds.committeeThreshold(
            new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0)),
            cc,
            false));
    assertEquals(
        new VotingThreshold.NoVotingThreshold(),
        RatifyThresholds.committeeThreshold(new GovAction.InfoAction(), cc, true));
  }
}
