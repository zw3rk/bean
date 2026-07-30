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

import com.zw3rk.bean.index.AccountingProviderTestFixture;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeMemberView;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #69: the public accounting facade exposes a rollback-aware Conway committee.
 */
final class Regression_69_CommitteeState {

  private static final long EPOCH_SLOTS = 86_400L;
  private static final Credential coldA =
      Credential.scriptHash(
          java.util.HexFormat.of()
              .parseHex("ff9babf23fef3f54ec29132c07a8e23807d7b395b143ecd8ff79f4c7"));
  private final Credential hotA = Credential.keyHash(Fixtures.hash28(0xA1));

  private static LedgerAccountingProjection conwayAccounting() {
    LedgerAccountingProjection accounting = AccountingProviderTestFixture.accounting();
    int[] majors = {2, 3, 4, 5, 7, 9};
    for (int index = 0; index < majors.length; index++) {
      accounting.apply(
          new IngestBlock(
              Fixtures.point((index + 1L) * EPOCH_SLOTS, 0x40 + index),
              index,
              List.of(),
              majors[index],
              0));
    }
    return accounting;
  }

  private static IngestBlock block(long slot, int hash, long blockNo, Cert cert) {
    return new IngestBlock(
        Fixtures.point(slot, hash), blockNo, List.of(Fixtures.btxCerts(true, cert)), 9, 0);
  }

  private static CommitteeMemberView member(LedgerAccountingProjection accounting) {
    return accounting.committee().orElseThrow().members().stream()
        .filter(candidate -> java.util.Arrays.equals(candidate.cold().hash(), coldA.hash()))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void committeeAuthorizationResignationAndRollbackUseThePublicFacade() {
    LedgerAccountingProjection accounting = conwayAccounting();
    long slot = 6L * EPOCH_SLOTS + 1L;
    IngestBlock authorized = block(slot, 0x51, 6, new Cert.AuthHotCommittee(coldA, hotA));
    accounting.apply(authorized);
    assertTrue(member(accounting).hot().isPresent());
    assertTrue(java.util.Arrays.equals(member(accounting).hot().orElseThrow().hash(), hotA.hash()));

    accounting.apply(block(slot + 1L, 0x52, 7, new Cert.ResignColdCommittee(coldA)));
    assertTrue(member(accounting).resigned());
    assertTrue(member(accounting).hot().isEmpty());

    accounting.rollbackTo(authorized.point());
    assertFalse(member(accounting).resigned());
    assertTrue(java.util.Arrays.equals(member(accounting).hot().orElseThrow().hash(), hotA.hash()));
  }
}
