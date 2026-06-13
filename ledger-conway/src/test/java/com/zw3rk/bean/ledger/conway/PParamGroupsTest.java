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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.PParamGroups.DRepGroup;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Classifying which protocol-parameter groups a {@code protocol_param_update} touches — the input
 * to ParameterChange threshold selection. Vectors are built to the upstream Conway CDDL keys and
 * the {@code ConwayPParams} {@code THKD} group tags (cardano-ledger {@code Conway/PParams.hs}).
 */
final class PParamGroupsTest {

  /** A {@code protocol_param_update} map with the given keys (values are arbitrary). */
  private static byte[] ppu(int... keys) {
    CborWriter w = new CborWriter().writeMapHeader(keys.length);
    for (int k : keys) {
      w.writeUInt(k).writeUInt(1); // key => (arbitrary) value
    }
    return w.toByteArray();
  }

  @Test
  void costModelsIsTechnicalAndNotSecurity() {
    // key 18 = cost_models → (Technical, NoStakePool): DReps vote (technical), SPOs do not.
    PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(18));
    assertEquals(Set.of(DRepGroup.TECHNICAL), m.dRepGroups());
    assertFalse(m.touchesSecurity());
  }

  @Test
  void maxTxSizeIsNetworkAndSecurity() {
    // key 3 = max tx size → (Network, Security): both DReps (network) and SPOs (security) vote.
    PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(3));
    assertEquals(Set.of(DRepGroup.NETWORK), m.dRepGroups());
    assertTrue(m.touchesSecurity());
  }

  @Test
  void govActionDepositIsGovernanceAndSecurity() {
    // key 30 = governance action deposit → (Gov, Security).
    PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(30));
    assertEquals(Set.of(DRepGroup.GOVERNANCE), m.dRepGroups());
    assertTrue(m.touchesSecurity());
  }

  @Test
  void multipleKeysUnionGroupsAndOrSecurity() {
    // 0 (Econ,Sec) + 8 (Tech,NoPool) + 24 (Net,NoPool) + 31 (Gov,NoPool).
    PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(0, 8, 24, 31));
    assertEquals(
        Set.of(DRepGroup.ECONOMIC, DRepGroup.TECHNICAL, DRepGroup.NETWORK, DRepGroup.GOVERNANCE),
        m.dRepGroups());
    assertTrue(m.touchesSecurity()); // key 0 is security-relevant
  }

  @Test
  void nonSecurityEconomicAndTechnicalOnly() {
    // 5 (Econ,NoPool) + 18 (Tech,NoPool): no security param touched.
    PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu(5, 18));
    assertEquals(Set.of(DRepGroup.ECONOMIC, DRepGroup.TECHNICAL), m.dRepGroups());
    assertFalse(m.touchesSecurity());
  }

  @Test
  void emptyUpdateTouchesNothing() {
    PParamGroups.Modified m = PParamGroups.modifiedGroups(ppu());
    assertTrue(m.dRepGroups().isEmpty());
    assertFalse(m.touchesSecurity());
  }
}
