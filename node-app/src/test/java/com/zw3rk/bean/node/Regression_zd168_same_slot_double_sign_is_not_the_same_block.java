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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.SelectView;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * ZD168: a same-slot self-double-sign has identical (block, slot, issuer, VRF) views (the VRF is a
 * deterministic function of slot, nonce and key) but different header hashes, so the #184 trusted
 * seed preference mistook the untrusted sibling for the same block. With the tip header hashes the
 * tie can be told apart. Count-first: by default the live choice does not move (the case is only
 * counted and logged); the redirect is behind {@code cardano.bean.reanchor.sameSlotHashTie}.
 */
final class Regression_zd168_same_slot_double_sign_is_not_the_same_block {

  private static final String SEED = "seed:3001";
  private static final String UNTRUSTED = "ledger-peer:3001";

  private static SelectView view() {
    byte[] vrf = new byte[64];
    vrf[0] = 0x22;
    return new SelectView(17_240L, 345_505L, new byte[28], 0L, vrf);
  }

  private static Map<String, SelectView> equalViews() {
    Map<String, SelectView> tips = new LinkedHashMap<>();
    tips.put(UNTRUSTED, view());
    tips.put(SEED, view());
    return tips;
  }

  private static byte[] hash(int b) {
    byte[] h = new byte[32];
    h[0] = (byte) b;
    return h;
  }

  @Test
  void enforcedADoubleSignedSiblingIsNotTheSameBlockSoTheSeedWins() {
    String chosen =
        TrustedPeerReanchorPolicy.preferTrustedSeedAtEqualHeight(
            UNTRUSTED,
            equalViews(),
            Set.of(SEED),
            peer -> peer.equals(SEED) ? hash(1) : hash(2),
            true);
    assertEquals(SEED, chosen);
  }

  @Test
  void countFirstTheDefaultDoesNotMoveTheChoiceButCountsTheCase() {
    long before = TrustedPeerReanchorPolicy.hashOnlyDivergences();
    String chosen =
        TrustedPeerReanchorPolicy.preferTrustedSeedAtEqualHeight(
            UNTRUSTED,
            equalViews(),
            Set.of(SEED),
            peer -> peer.equals(SEED) ? hash(1) : hash(2),
            false);
    assertEquals(UNTRUSTED, chosen, "gate off: the live choice is unchanged");
    assertEquals(before + 1, TrustedPeerReanchorPolicy.hashOnlyDivergences());
  }

  @Test
  void theSameBlockHashStillMeansNoRedirectEvenEnforced() {
    String chosen =
        TrustedPeerReanchorPolicy.preferTrustedSeedAtEqualHeight(
            UNTRUSTED, equalViews(), Set.of(SEED), peer -> hash(7), true);
    assertEquals(UNTRUSTED, chosen, "identical tip hash is the same block: keep the winner");
  }

  @Test
  void anUnknownTipHashKeepsTheOldIdentityTest() {
    String chosen =
        TrustedPeerReanchorPolicy.preferTrustedSeedAtEqualHeight(
            UNTRUSTED, equalViews(), Set.of(SEED), peer -> null, true);
    assertEquals(UNTRUSTED, chosen);
  }
}
