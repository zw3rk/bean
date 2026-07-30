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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ActionTallyView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CommitteeView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CurrentPoolView;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Compile/runtime boundary guard for the temporary provider-backed bean-index wrapper.
 *
 * <p>Behavioral parity stays pinned by the existing pool/account, governance/committee, HTTP, and
 * regression tests. This guard fixes the neutral delegation seam those tests must use after the
 * atomic migration without exposing the provider instance itself.
 */
final class LedgerAccountingProjectionNeutralBoundaryTest {

  @Test
  void wrapperExposesOnlyTheThreeRequiredNeutralAccountingQueries() throws Exception {
    Method currentPool = LedgerAccountingProjection.class.getMethod("currentPool", byte[].class);
    Method committee = LedgerAccountingProjection.class.getMethod("committee");
    Method actionTally = LedgerAccountingProjection.class.getMethod("actionTally", ActionId.class);

    assertEquals(
        Optional.class, currentPool.getReturnType(), "currentPool preserves absence explicitly");
    assertEquals(
        "java.util.Optional<" + CurrentPoolView.class.getName() + ">",
        currentPool.getGenericReturnType().getTypeName());
    assertEquals(
        Optional.class, committee.getReturnType(), "committee preserves absence explicitly");
    assertEquals(
        "java.util.Optional<" + CommitteeView.class.getName() + ">",
        committee.getGenericReturnType().getTypeName());
    assertEquals(
        Optional.class, actionTally.getReturnType(), "actionTally preserves absence explicitly");
    assertEquals(
        "java.util.Optional<" + ActionTallyView.class.getName() + ">",
        actionTally.getGenericReturnType().getTypeName());
  }

  @Test
  void wrapperDoesNotExposeItsProviderInstance() {
    assertTrue(
        ScanGovApi.GovernanceQueryService.class.isAssignableFrom(LedgerAccountingProjection.class),
        "BeanIndexMain/ScanGov wire the temporary wrapper directly, with no new legacy adapter");
    assertFalse(
        Arrays.stream(LedgerAccountingProjection.class.getMethods())
            .anyMatch(
                method -> method.getName().equals("provider") && method.getParameterCount() == 0),
        "the temporary wrapper delegates neutral values; it must not leak the provider instance");
  }
}
