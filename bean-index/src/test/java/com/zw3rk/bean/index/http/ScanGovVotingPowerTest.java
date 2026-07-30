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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.GovernanceStateTracker;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.ToLongFunction;
import org.junit.jupiter.api.Test;

/**
 * {@link ScanGovApi} serving a DRep's stake-weighted voting power from the vote-delegation graph +
 * an injected known-stake source (synthetic ground truth), and falling back to the honest null stub
 * when the graph/stake source is absent or a DRep has no vote-delegators.
 */
final class ScanGovVotingPowerTest {

  private final Credential drepA = Credential.keyHash(Fixtures.hash28(0xA0));
  private final Credential drepEmpty = Credential.keyHash(Fixtures.hash28(0xC0));
  private final Credential s1 = Credential.keyHash(Fixtures.hash28(0x01));
  private final Credential s2 = Credential.keyHash(Fixtures.hash28(0x02));

  private final ToLongFunction<Credential> stake =
      c -> Map.of(s1, 12_000_000L, s2, 8_000_000L).getOrDefault(c, 0L);

  /** A LedgerProjection with drepA + drepEmpty registered. */
  private LedgerProjection ledger() {
    LedgerProjection ledger = new LedgerProjection();
    ledger.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10,
                        List.of(
                            new Cert.RegDRep(drepA, 500_000L, Optional.empty()),
                            new Cert.RegDRep(drepEmpty, 500_000L, Optional.empty())))))));
    return ledger;
  }

  /** A tracker with s1 + s2 vote-delegated to drepA. */
  private GovernanceStateTracker tracker() {
    GovernanceStateTracker t = new GovernanceStateTracker();
    t.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxCerts(
                    true,
                    new Cert.DelegStaking(s1, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drepA))),
                    new Cert.DelegStaking(
                        s2, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drepA)))))));
    return t;
  }

  @Test
  void servesStakeWeightedVotingPower() {
    LedgerProjection ledger = ledger();
    ScanGovApi api =
        new ScanGovApi(
            ledger, Fixtures.legacyGovernanceQueries(ledger, tracker(), stake, null, null, null));
    String drep = api.drep(Fixtures.registryCredential(drepA)).orElseThrow();
    // s1 (12M) + s2 (8M) = 20M.
    assertTrue(drep.contains("\"votingPower\":20000000"), drep);
  }

  @Test
  void registeredDRepWithNoDelegatorsHasZeroPower() {
    LedgerProjection ledger = ledger();
    ScanGovApi api =
        new ScanGovApi(
            ledger, Fixtures.legacyGovernanceQueries(ledger, tracker(), stake, null, null, null));
    String drep = api.drep(Fixtures.registryCredential(drepEmpty)).orElseThrow();
    assertTrue(drep.contains("\"votingPower\":0"), drep);
  }

  @Test
  void withoutTheGraphOrStakeSourceVotingPowerStaysStubbed() {
    // No tracker/stake source → honest null stub (the default single-arg constructor path).
    ScanGovApi stubbed = new ScanGovApi(ledger());
    assertTrue(
        stubbed
            .drep(Fixtures.registryCredential(drepA))
            .orElseThrow()
            .contains("\"votingPower\":null"));
    // Tracker present but no stake source → still null (cannot weight without stake).
    LedgerProjection noStakeLedger = ledger();
    ScanGovApi noStake =
        new ScanGovApi(
            noStakeLedger,
            Fixtures.legacyGovernanceQueries(noStakeLedger, tracker(), null, null, null, null));
    assertTrue(
        noStake
            .drep(Fixtures.registryCredential(drepA))
            .orElseThrow()
            .contains("\"votingPower\":null"));
  }
}
