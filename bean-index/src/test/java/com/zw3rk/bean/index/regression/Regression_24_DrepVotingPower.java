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
package com.zw3rk.bean.index.regression;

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
 * Regression for task #24 (cardanoscan governance stubs). The DRep {@code votingPower} field was
 * null-stubbed because the vote-delegation → DRep edge is dropped by {@link LedgerProjection} (its
 * {@code delegate()} keeps only the stake→pool half of a delegation and returns {@code null} for
 * the vote target). This pins the <b>combined stake+vote</b> case: a {@code stake_vote_reg_deleg}
 * certificate delegates a credential's stake to a pool <em>and</em> its vote to a DRep — the vote
 * half {@link LedgerProjection} discards. The {@link GovernanceStateTracker} must attribute that
 * credential's stake to the DRep so {@link ScanGovApi} serves a real {@code votingPower} instead of
 * {@code null}.
 */
final class Regression_24_DrepVotingPower {

  @Test
  void stakeVoteDelegationAttributesStakeToTheDRep() {
    Credential drep = Credential.keyHash(Fixtures.hash28(0xA0));
    Credential staker = Credential.keyHash(Fixtures.hash28(0x01));
    byte[] pool = Fixtures.hash28(0x0B);

    LedgerProjection ledger = new LedgerProjection();
    ledger.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btxStateEvents(
                    Fixtures.txCerts(
                        0x10, List.of(new Cert.RegDRep(drep, 500_000L, Optional.empty())))))));

    // A stake_vote_reg_deleg: stake → pool AND vote → drep (the vote half LedgerProjection drops).
    GovernanceStateTracker gov = new GovernanceStateTracker();
    gov.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btxCerts(
                    true,
                    new Cert.RegDeleg(
                        staker,
                        new Cert.Delegatee.StakeVote(pool, new Cert.DRep.Cred(drep)),
                        2_000_000L)))));

    ToLongFunction<Credential> stake = c -> Map.of(staker, 42_000_000L).getOrDefault(c, 0L);
    ScanGovApi api =
        new ScanGovApi(
            ledger, Fixtures.legacyGovernanceQueries(ledger, gov, stake, null, null, null));
    String drepJson = api.drep(Fixtures.registryCredential(drep)).orElseThrow();
    assertTrue(drepJson.contains("\"votingPower\":42000000"), drepJson);
  }
}
