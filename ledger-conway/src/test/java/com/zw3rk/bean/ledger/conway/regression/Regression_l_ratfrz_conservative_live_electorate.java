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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader;
import com.zw3rk.bean.ledger.conway.VoteTally;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>L-RATFRZ</b>, the ledger half. The recurring RATIFY monitor tallies a live DRep
 * distribution, so its electorate must be live too: every DRep registered at the snapshot point
 * (the {@code VState}, not only the ones registered later), and — since no live source tracks
 * {@code drepExpiry} exactly — a tally that stays conservative: no registered DRep is called
 * expired, and a Yes counts only when it is provably from an unexpired DRep.
 */
final class Regression_l_ratfrz_conservative_live_electorate {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final Credential YES_DREP = Credential.keyHash(filled(28, 0x01));
  private static final Credential NO_DREP = Credential.keyHash(filled(28, 0x02));

  private static DRepStakeDistribution distribution() {
    Map<DRep, Long> m = new LinkedHashMap<>();
    m.put(new DRep.Credentialed(YES_DREP), 600L);
    m.put(new DRep.Credentialed(NO_DREP), 400L);
    return new DRepStakeDistribution(m);
  }

  @Test
  void anUnprovableYesIsDroppedFromBothSides() {
    Ratio r =
        VoteTally.dRepAcceptedRatio(
            distribution(),
            Map.of(YES_DREP, Vote.YES, NO_DREP, Vote.NO),
            false,
            c -> false,
            c -> false);
    assertEquals(
        Ratio.ZERO,
        r,
        "a Yes we cannot prove live is ignored; the No stays: 0 / 400, never above upstream");
  }

  @Test
  void aProvableYesCountsExactlyAsBefore() {
    Map<Credential, Vote> votes = Map.of(YES_DREP, Vote.YES, NO_DREP, Vote.NO);
    assertEquals(
        VoteTally.dRepAcceptedRatio(distribution(), votes, false, c -> false),
        VoteTally.dRepAcceptedRatio(distribution(), votes, false, c -> false, c -> true),
        "with every Yes provable the gated tally is the ungated one, byte for byte");
    assertEquals(
        Ratio.of(3, 5),
        VoteTally.dRepAcceptedRatio(distribution(), votes, false, c -> false, c -> true));
  }

  @Test
  void theRegisteredDRepsComeFromTheSnapshotVState() {
    // VState = [ {drep_credential => DRepState}, committee_state, num_dormant_epochs ]
    CborWriter w = new CborWriter().writeArrayHeader(3).writeMapHeader(2);
    for (Credential c : new Credential[] {YES_DREP, NO_DREP}) {
      w.writeArrayHeader(2).writeUInt(0).writeBytes(c.hash());
      w.writeArrayHeader(4).writeUInt(300).writeNull().writeUInt(500_000_000L).writeArrayHeader(0);
    }
    w.writeMapHeader(0).writeUInt(0);
    assertEquals(
        Set.of(YES_DREP, NO_DREP), SnapshotGovStateLoader.decodeRegisteredDReps(w.toByteArray()));
  }
}
