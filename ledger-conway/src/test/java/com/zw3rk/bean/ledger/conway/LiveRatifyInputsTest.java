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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.SpoStake;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The live RATIFY-input assembly (HE-B1). Verifies the parts that are <b>live</b> — the DRep stake
 * distribution (joined from the live vote-delegation map + per-credential stake) and the SPO stakes
 * + total active stake — are assembled correctly; the best-effort inputs (committee/expiry/DRep
 * expiry) are passed through verbatim, so the oracle soak verifies those, not this unit test.
 */
final class LiveRatifyInputsTest {

  private static Credential key(int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return Credential.keyHash(h);
  }

  @Test
  void assemblesLiveDRepDistributionAndSpoStakes() {
    Credential drepA = key(0xA1);
    Credential s1 = key(0x01);
    Credential s2 = key(0x02);
    Credential poolP = key(0x70);
    Credential poolQ = key(0x71);

    // Live vote-delegation map: s1, s2 → registered DRep A.
    VoteDelegationState delegationState =
        VoteDelegationState.EMPTY
            .applyTx(new TxDelegations(List.of(), List.of(drepA), List.of()))
            .applyTx(
                new TxDelegations(
                    List.of(
                        new VoteDelegation(s1, new DRep.Credentialed(drepA)),
                        new VoteDelegation(s2, new DRep.Credentialed(drepA))),
                    List.of(),
                    List.of()));
    Map<Credential, Long> stake = Map.of(s1, 100L, s2, 250L);
    Map<Credential, Long> poolStakes = Map.of(poolP, 4_000L, poolQ, 6_000L);

    CommitteeState committee = new CommitteeState(List.of(), Ratio.ZERO, false, false);
    Inputs inputs =
        LiveRatifyInputs.assemble(
            delegationState,
            c -> stake.getOrDefault(c, 0L),
            poolStakes,
            cred -> false, // best-effort: no DRep expired
            committee,
            id -> 1_000_000L, // best-effort: far-future expiry
            GovernanceEnactment.UNBOUNDED_TREASURY); // no withdrawal in this fixture

    // DRep distribution is the live keystone: s1 + s2 = 350 backing DRep A.
    assertEquals(350L, inputs.dRepDistribution().stakeOf(new DRep.Credentialed(drepA)));
    assertEquals(1, inputs.dRepDistribution().perDRep().size());

    // SPO stakes + total are live; each pool defaults to NO (matches buildInputs).
    assertEquals(10_000L, inputs.totalActiveStake(), "total = sum of per-pool stake");
    assertEquals(2, inputs.spoStakes().size());
    for (SpoStake spo : inputs.spoStakes()) {
      assertEquals(VoteTally.DefaultVote.NO, spo.defaultVote());
    }

    // Best-effort inputs pass through verbatim.
    assertEquals(committee, inputs.committee());
    assertTrue(inputs.expiresAfter().applyAsLong(new Governance.GovActionId(new byte[32], 0)) > 0);
  }

  @Test
  void unregisteredDRepStakeIsExcludedLikeUpstream() {
    Credential drepReg = key(0xA1);
    Credential drepUnreg = key(0xC1);
    Credential s1 = key(0x01);
    Credential s2 = key(0x02);
    VoteDelegationState delegationState =
        VoteDelegationState.EMPTY
            .applyTx(new TxDelegations(List.of(), List.of(drepReg), List.of()))
            .applyTx(
                new TxDelegations(
                    List.of(
                        new VoteDelegation(s1, new DRep.Credentialed(drepReg)),
                        new VoteDelegation(s2, new DRep.Credentialed(drepUnreg))),
                    List.of(),
                    List.of()));
    Map<Credential, Long> stake = Map.of(s1, 100L, s2, 999L);

    Inputs inputs =
        LiveRatifyInputs.assemble(
            delegationState,
            c -> stake.getOrDefault(c, 0L),
            Map.of(),
            cred -> false,
            new CommitteeState(List.of(), Ratio.ZERO, false, false),
            id -> 1_000_000L,
            GovernanceEnactment.UNBOUNDED_TREASURY);

    // Stake behind the unregistered DRep is dropped; only the registered DRep's stake counts.
    assertEquals(100L, inputs.dRepDistribution().stakeOf(new DRep.Credentialed(drepReg)));
    assertEquals(0L, inputs.dRepDistribution().stakeOf(new DRep.Credentialed(drepUnreg)));
    assertEquals(0L, inputs.totalActiveStake());
  }
}
