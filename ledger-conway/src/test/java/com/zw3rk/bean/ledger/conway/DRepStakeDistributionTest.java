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

import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations;
import com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Increment 3c: weighting the vote-delegation map by stake into a {@link DRepStakeDistribution}.
 * Mirrors the upstream {@code computeDRepDistr} (cardano-ledger {@code
 * Conway/Governance/DRepPulser.hs}): stake delegated to an <em>unregistered</em> DRep credential is
 * excluded; the always-abstain / always-no-confidence pseudo-DReps are aggregated as ordinary
 * entries of a single {@code Map<DRep, stake>}.
 */
final class DRepStakeDistributionTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Credential key(int b) {
    return Credential.keyHash(filled(28, b));
  }

  @Test
  void sumsStakePerRegisteredDRep() {
    Credential drepA = key(0xA1);
    Credential drepB = key(0xB1);
    Credential s1 = key(0x01);
    Credential s2 = key(0x02);
    Credential s3 = key(0x03);
    VoteDelegationState state =
        VoteDelegationState.EMPTY
            .applyTx(new TxDelegations(List.of(), List.of(drepA, drepB), List.of()))
            .applyTx(
                new TxDelegations(
                    List.of(
                        new VoteDelegation(s1, new DRep.Credentialed(drepA)),
                        new VoteDelegation(s2, new DRep.Credentialed(drepA)),
                        new VoteDelegation(s3, new DRep.Credentialed(drepB))),
                    List.of(),
                    List.of()));
    Map<Credential, Long> stake = Map.of(s1, 100L, s2, 200L, s3, 50L);

    DRepStakeDistribution d = DRepStakeDistribution.from(state, c -> stake.getOrDefault(c, 0L));
    assertEquals(300L, d.stakeOf(new DRep.Credentialed(drepA))); // s1 + s2
    assertEquals(50L, d.stakeOf(new DRep.Credentialed(drepB)));
    assertEquals(2, d.perDRep().size());
  }

  @Test
  void excludesStakeDelegatedToUnregisteredDRep() {
    Credential drepReg = key(0xA1);
    Credential drepUnreg = key(0xC1); // never registered
    Credential s1 = key(0x01);
    Credential s2 = key(0x02);
    VoteDelegationState state =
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

    DRepStakeDistribution d = DRepStakeDistribution.from(state, c -> stake.getOrDefault(c, 0L));
    assertEquals(100L, d.stakeOf(new DRep.Credentialed(drepReg)));
    assertEquals(0L, d.stakeOf(new DRep.Credentialed(drepUnreg))); // excluded
    assertFalse(d.perDRep().containsKey(new DRep.Credentialed(drepUnreg)));
    assertEquals(1, d.perDRep().size());
  }

  @Test
  void aggregatesAbstainAndNoConfidence() {
    Credential s1 = key(0x01);
    Credential s2 = key(0x02);
    Credential s3 = key(0x03);
    VoteDelegationState state =
        VoteDelegationState.EMPTY.applyTx(
            new TxDelegations(
                List.of(
                    new VoteDelegation(s1, new DRep.Abstain()),
                    new VoteDelegation(s2, new DRep.Abstain()),
                    new VoteDelegation(s3, new DRep.NoConfidence())),
                List.of(),
                List.of()));
    Map<Credential, Long> stake = Map.of(s1, 10L, s2, 20L, s3, 30L);

    DRepStakeDistribution d = DRepStakeDistribution.from(state, c -> stake.getOrDefault(c, 0L));
    assertEquals(30L, d.stakeOf(new DRep.Abstain())); // pseudo-DRep needs no registration
    assertEquals(30L, d.stakeOf(new DRep.NoConfidence()));
  }

  @Test
  void emptyWhenNoDelegations() {
    DRepStakeDistribution d = DRepStakeDistribution.from(VoteDelegationState.EMPTY, c -> 1L);
    assertEquals(0, d.perDRep().size());
    assertEquals(0L, d.stakeOf(new DRep.Abstain()));
  }
}
