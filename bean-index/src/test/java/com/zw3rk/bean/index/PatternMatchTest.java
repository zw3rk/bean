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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.kalxas.adapter.LedgerAddressAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import org.junit.jupiter.api.Test;

/** The per-match {@link Pattern#matches} predicate, per variant (ADR-0011; rules 4/8). */
final class PatternMatchTest {

  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final AssetId bean = KalxasFixtures.asset(0x0A, "BEAN");
  private final Match m =
      Match.created(
          new OutputRef(Fixtures.txId(0x10), 0),
          0,
          addrA,
          1_000_000L,
          KalxasFixtures.oneAsset(bean, 5),
          Match.DatumRef.NONE,
          null,
          Fixtures.point(100, 0xA1));

  @Test
  void matchesPerVariant() {
    assertTrue(Pattern.any().matches(m));

    assertTrue(new Pattern.Address(addrA).matches(m));
    assertFalse(new Pattern.Address(Fixtures.baseAddress(0x09, 0x09)).matches(m));

    assertTrue(new Pattern.Payment(LedgerAddressAdapter.paymentCredentialOf(addrA)).matches(m));
    assertTrue(new Pattern.Stake(LedgerAddressAdapter.stakeCredentialOf(addrA)).matches(m));

    assertTrue(new Pattern.Asset(bean.policyId(), bean.assetName()).matches(m));
    assertTrue(new Pattern.Asset(bean.policyId(), null).matches(m), "whole policy");
    assertFalse(new Pattern.Asset(Fixtures.hash28(0xEE), null).matches(m));

    assertTrue(new Pattern.OutputReference(m.ref()).matches(m));
    assertFalse(new Pattern.OutputReference(new OutputRef(Fixtures.txId(0x99), 0)).matches(m));
  }
}
