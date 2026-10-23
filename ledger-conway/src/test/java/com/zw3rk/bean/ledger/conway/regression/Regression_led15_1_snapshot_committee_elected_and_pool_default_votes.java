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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import com.zw3rk.bean.ledger.conway.LiveRatifyInputs;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.ledger.conway.VoteTally;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * LED15-1 — the snapshot RATIFY inputs read the committee's elected flag (not its size) and each
 * pool's default vote from its reward-account DRep delegation.
 *
 * <p>Upstream reads {@code isSJust ensCommittee} for the elected flag ({@code
 * Conway/Governance/Internal.hs:371,505-508}), so an elected committee whose members all left (a
 * motion of no confidence passed but the committee was re-elected, or every term lapsed together)
 * is still elected. Bean derived the flag from a non-empty member map, so an elected-but-empty
 * committee tallied as unelected. Likewise every pool defaulted to {@code NO}, while upstream falls
 * back to what the pool's reward account delegates to ({@code Conway/Rules/Ratify.hs:216-224}): a
 * pool delegating to always-abstain must leave the SPO denominator, or SPO-gated actions
 * under-ratify.
 */
final class Regression_led15_1_snapshot_committee_elected_and_pool_default_votes {

  private static final Credential POOL_ABSTAIN = Credential.keyHash(filled(28, 0xA1));
  private static final Credential POOL_NO_CONFIDENCE = Credential.keyHash(filled(28, 0xA2));
  private static final Credential POOL_PLAIN = Credential.keyHash(filled(28, 0xA3));
  private static final Credential MEMBER = Credential.keyHash(filled(28, 0xB1));

  private static final Map<Credential, Long> POOL_STAKES =
      Map.of(POOL_ABSTAIN, 1_000L, POOL_NO_CONFIDENCE, 2_000L, POOL_PLAIN, 3_000L);

  /**
   * (−) An elected-but-empty committee ({@code committeeElected = true}, no members) is elected —
   * before the fix the empty member map made it unelected.
   */
  @Test
  void anElectedButEmptyCommitteeIsElected() {
    SnapshotGovState seed = seed(true, Map.of());
    GovernanceEnactment.Inputs inputs =
        SnapshotGovStateLoader.buildInputs(seed, Map.of(), 10, 0, 0);

    assertTrue(inputs.committee().elected(), "the StrictMaybe tag decides, not the member count");
    assertTrue(
        inputs.committee().healthy(),
        "0 active members meet committee_min_size 0 once the committee is elected");
  }

  /**
   * (−) Pools whose reward accounts delegate to the pseudo-DReps carry those defaults into the
   * inputs — before the fix every pool defaulted to {@code NO}.
   */
  @Test
  void poolDefaultVotesFollowRewardAccountDelegation() {
    SnapshotGovState seed = seed(false, Map.of());
    GovernanceEnactment.Inputs inputs =
        SnapshotGovStateLoader.buildInputs(
            seed,
            Map.of(),
            Regression_led15_1_snapshot_committee_elected_and_pool_default_votes::defaultVote,
            10,
            0,
            0);

    assertEquals(
        VoteTally.DefaultVote.ABSTAIN,
        defaultVoteOf(inputs, POOL_ABSTAIN),
        "a pool delegating to always-abstain abstains");
    assertEquals(
        VoteTally.DefaultVote.NO_CONFIDENCE,
        defaultVoteOf(inputs, POOL_NO_CONFIDENCE),
        "a pool delegating to always-no-confidence carries NO_CONFIDENCE");
    assertEquals(
        VoteTally.DefaultVote.NO, defaultVoteOf(inputs, POOL_PLAIN), "anything else stays NO");
  }

  /**
   * The delegation→default mapping the snapshot boot wires (pool reward account → {@code
   * LiveRatifyInputs.defaultVote}) answers the upstream cases.
   */
  @Test
  void theDefaultVoteMappingMatchesUpstream() {
    assertEquals(
        VoteTally.DefaultVote.ABSTAIN,
        LiveRatifyInputs.defaultVote(Optional.of(new DelegationCerts.DRep.Abstain())));
    assertEquals(
        VoteTally.DefaultVote.NO_CONFIDENCE,
        LiveRatifyInputs.defaultVote(Optional.of(new DelegationCerts.DRep.NoConfidence())));
    assertEquals(
        VoteTally.DefaultVote.NO,
        LiveRatifyInputs.defaultVote(Optional.of(new DelegationCerts.DRep.Credentialed(MEMBER))));
    assertEquals(VoteTally.DefaultVote.NO, LiveRatifyInputs.defaultVote(Optional.empty()));
  }

  /**
   * (+) An unelected committee is still unelected (and unhealthy) even with members left — the flag
   * must be read, not assumed from either direction.
   */
  @Test
  void anUnelectedCommitteeWithMembersIsNotElected() {
    SnapshotGovState seed = seed(false, Map.of(MEMBER, 100L));
    GovernanceEnactment.Inputs inputs =
        SnapshotGovStateLoader.buildInputs(seed, Map.of(), 10, 1, 0);

    assertFalse(inputs.committee().elected(), "SNothing stays unelected with members present");
    assertFalse(inputs.committee().healthy(), "an unelected committee is never healthy");
  }

  /**
   * (+) The 5-arg overload keeps the NO-for-every-pool default — the exact answer for a {@code
   * HardForkInitiation} and the conservative one otherwise.
   */
  @Test
  void theFiveArgOverloadKeepsNoForEveryPool() {
    SnapshotGovState seed = seed(false, Map.of());
    GovernanceEnactment.Inputs inputs =
        SnapshotGovStateLoader.buildInputs(seed, Map.of(), 10, 0, 0);

    for (GovernanceEnactment.SpoStake spo : inputs.spoStakes()) {
      assertEquals(
          VoteTally.DefaultVote.NO, spo.defaultVote(), "the default overload stays all-NO");
    }
    assertEquals(
        6_000L, inputs.totalActiveStake(), "the stake total is the per-pool sum either way");
  }

  // ---- harness ----------------------------------------------------------------------------------

  /** The test's delegation-derived resolver: what the snapshot boot wires per pool. */
  private static VoteTally.DefaultVote defaultVote(Credential pool) {
    if (pool.equals(POOL_ABSTAIN)) {
      return LiveRatifyInputs.defaultVote(Optional.of(new DelegationCerts.DRep.Abstain()));
    }
    if (pool.equals(POOL_NO_CONFIDENCE)) {
      return LiveRatifyInputs.defaultVote(Optional.of(new DelegationCerts.DRep.NoConfidence()));
    }
    return LiveRatifyInputs.defaultVote(Optional.empty());
  }

  private static VoteTally.DefaultVote defaultVoteOf(
      GovernanceEnactment.Inputs inputs, Credential pool) {
    return inputs.spoStakes().stream()
        .filter(spo -> spo.poolId().equals(pool))
        .findFirst()
        .orElseThrow(() -> new AssertionError("pool missing from inputs: " + pool))
        .defaultVote();
  }

  private static SnapshotGovState seed(boolean elected, Map<Credential, Long> members) {
    return new SnapshotGovState(
        GovState.EMPTY,
        new LinkedHashMap<>(members),
        Ratio.of(1, 2),
        Map.of(),
        List.of(),
        new DRepStakeDistribution(Map.of()),
        Map.of(),
        new LinkedHashMap<>(POOL_STAKES),
        elected);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
