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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.CommitteeStateTracker;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #69 (constitutional-committee state). The cardanoscan {@code
 * governance.committeeState} field was permanently null-stubbed: bean-index tracked only the tabled
 * governance proposals + raw votes, never the enacted committee membership, so {@code
 * /governance/committee} could not be served. This pins that the {@link CommitteeStateTracker} (the
 * seeded committee folded with the {@code auth_committee_hot}/{@code resign_committee_cold} certs)
 * now backs a real, <b>rollback-aware</b> committee on {@link ScanGovApi}: a member's
 * hot-credential authorization is served, a resignation clears it, and a rollback restores the
 * prior committee — none of which the old null stub could express.
 */
final class Regression_69_CommitteeState {

  private final Credential coldA = Credential.keyHash(Fixtures.hash28(0xA0));
  private final Credential hotA = Credential.keyHash(Fixtures.hash28(0xA1));

  private static IngestBlock block(long slot, int hash, long blockNo, Cert cert) {
    return new IngestBlock(
        Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btxCerts(true, cert)));
  }

  @Test
  void committeeStateIsServedFoldedAndRollbackAware() {
    Map<Credential, Long> seed = new LinkedHashMap<>();
    seed.put(coldA, 500L);
    CommitteeStateTracker committee = new CommitteeStateTracker(seed, Ratio.of(2, 3));
    LedgerProjection ledger = new LedgerProjection();
    ScanGovApi api =
        new ScanGovApi(
            ledger,
            Fixtures.legacyGovernanceQueries(ledger, null, null, committee, () -> 400L, null));

    // Baseline: the member exists but has not authorized a hot credential.
    assertTrue(api.committeeState().contains("\"status\":\"notAuthorized\""));

    // Block 1: authorize hotA → the member counts, its hot credential is served (not the old null).
    committee.apply(block(100, 0x11, 1, new Cert.AuthHotCommittee(coldA, hotA)));
    String authorized = api.committeeState();
    assertFalse(authorized.contains("\"committeeState\":null"), authorized);
    assertTrue(
        authorized.contains(
            "\"hotKeyHex\":\"" + java.util.HexFormat.of().formatHex(hotA.hash()) + "\""),
        authorized);
    assertTrue(authorized.contains("\"status\":\"active\""), authorized);
    assertTrue(authorized.contains("\"activeMemberCount\":1"), authorized);

    // Block 2: the member resigns → its hot credential stops counting.
    committee.apply(block(200, 0x22, 2, new Cert.ResignColdCommittee(coldA)));
    String resigned = api.committeeState();
    assertTrue(resigned.contains("\"status\":\"resigned\""), resigned);
    assertTrue(resigned.contains("\"activeMemberCount\":0"), resigned);

    // Rollback block 2: the authorization is restored — the fold is rollback-aware.
    committee.rollbackTo(Fixtures.point(100, 0x11));
    String rolledBack = api.committeeState();
    assertTrue(rolledBack.contains("\"status\":\"active\""), rolledBack);
    assertTrue(rolledBack.contains("\"activeMemberCount\":1"), rolledBack);
  }
}
