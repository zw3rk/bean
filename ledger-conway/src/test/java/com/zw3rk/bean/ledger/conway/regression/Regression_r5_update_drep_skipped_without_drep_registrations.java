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

import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.HOT;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.MEMBER;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.armed;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.certState;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.committee;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.gov;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.structuredRefusal;
import static com.zw3rk.bean.ledger.conway.regression.Ndc4CommitteeFixture.withCerts;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * S4-R5-C2 — a committee-only pass (registration rules armed, but no DRep registrations pinned and
 * no certificate state required) judges its committee certificates and skips {@code
 * Cert.UpdateDRep} instead of throwing {@code NullPointerException} on the unwired registrations.
 * The {@code UpdateDRep} arm needs the same {@code when dreps} guard its four sibling DRep arms
 * already carry.
 */
final class Regression_r5_update_drep_skipped_without_drep_registrations {

  private static final int PV = 10;

  @Test
  void anUpdateDrepIsSkippedWhenNoDrepRegistrationsAreWired() {
    LedgerValidator validator = armed(certState(committee(Map.of(), MEMBER)), gov(), PV, false);
    Transaction tx =
        withCerts(1, new Cert.AuthHotCommittee(MEMBER, HOT), new Cert.UpdateDRep(MEMBER));
    assertEquals(
        Optional.empty(),
        structuredRefusal(validator, tx),
        "with no DRep registrations wired the UpdateDRep arm must be skipped, not dereferenced");
  }
}
