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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS49 item 3 (reported by WS48). {@link GenesisStakingReplay} — the quarantined, off-production-
 * path from-genesis harness (class doc: "a production rule must not be taken from it") — folds
 * committee hot-key authorizations ({@link GenesisStakingReplay#committeeAuthSink}) and evolves
 * committee membership on an enacted {@code UpdateCommittee} ({@link
 * GenesisStakingReplay#foldIfUpdateCommittee}), but never intersected the two: a member removed by
 * an enacted {@code UpdateCommittee} kept its folded hot key, so a later {@code UpdateCommittee}
 * re-adding the same cold credential (without a fresh authorization) would seat it WITH a hot key —
 * the same divergence WS48 fixed on the production path ({@code
 * GovernanceTracker.pruneCommitteeHotKeys}, cardano-ledger {@code a8202cd7f3} {@code
 * Conway/Rules/Epoch.hs:325,345-347}).
 *
 * <p>{@code committeeAuthSink()} (widened to package-visible) is the harness's own test seam: it
 * seeds a hot key directly, without a block fixture.
 *
 * <p>(−) A member removed by an enacted {@code UpdateCommittee} loses its hot key. (+) A member the
 * same enactment keeps stays seated with its key (the prune must not be indiscriminate).
 */
final class Regression_ws49_genesis_replay_prunes_committee_hot_keys {

  private static byte[] f28(int b) {
    byte[] a = new byte[28];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static final Credential COLD_A = Credential.keyHash(f28(0xA1));
  private static final Credential COLD_B = Credential.keyHash(f28(0xB1));
  private static final Credential HOT_A = Credential.keyHash(f28(0xA2));
  private static final Credential HOT_B = Credential.keyHash(f28(0xB2));

  /** The same minimal served-pparams fixture {@code GenesisStakingReplayTest} uses. */
  private static final byte[] PPARAMS = HexFormat.of().parseHex("8D000000000000000000000000820A00");

  @Test
  void aRemovedMembersHotKeyIsPrunedWhileASurvivingMembersIsKept() {
    GenesisStakingReplay replay =
        new GenesisStakingReplay(
            new LedgerState(), new GovernanceTracker(), EpochSchedule.forNetwork("preview"));
    // Seed a 2-member committee (A, B), both expiring at epoch 100, quorum 1/2 — as the existing
    // enactedUpdateCommitteeEvolvesTheCommittee test does.
    replay.enableRatify(PPARAMS, Map.of(COLD_A, 100L, COLD_B, 100L), Ratio.of(1, 2), 30L, 0L);
    // Both members authorize a hot key (the harness's own seam, not a decoded certificate).
    replay.committeeAuthSink().authorize(COLD_A, HOT_A);
    replay.committeeAuthSink().authorize(COLD_B, HOT_B);
    assertEquals(Map.of(COLD_A, HOT_A, COLD_B, HOT_B), replay.committeeHotKeys(), "fixture");

    // An enacted UpdateCommittee: remove A (B is untouched).
    GovAction.UpdateCommittee uc =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(COLD_A),
            List.of(),
            new Governance.UnitInterval(BigInteger.valueOf(1), BigInteger.valueOf(2)));
    replay.foldIfUpdateCommittee(uc);

    assertEquals(Map.of(COLD_B, 100L), replay.committeeMembers(), "fixture: A removed");
    assertFalse(
        replay.committeeHotKeys().containsKey(COLD_A),
        "A's hot key must not survive the boundary that removed it");
    assertTrue(
        replay.committeeHotKeys().containsKey(COLD_B),
        "B is still a member; its key must not be pruned");
    assertEquals(HOT_B, replay.committeeHotKeys().get(COLD_B));
  }
}
