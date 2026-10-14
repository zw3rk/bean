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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * X32 (the lifetime half): the expiry the replay's RATIFY inputs use is the {@code
 * govActionLifetime} in force, so it follows an enacted {@code ParameterChange} of key 29. The
 * ledger records the enacted value ({@link LedgerState#govActionLifetime}); the replay kept the
 * seeded one. Rule: a proposal expires {@code govActionLifetime} epochs after it is proposed, from
 * the parameters in force (cardano-ledger a8202cd7f3 {@code Conway/Rules/Gov.hs:417, :562};
 * conway-1.22.1.0 {@code :428, :574}); ENACT applies the update ({@code Conway/Rules/Enact.hs:
 * 89-91}, both trees).
 */
final class Regression_x32_replay_ratify_expiry_follows_the_enacted_lifetime {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");
  private static final GovActionId ID = new GovActionId(new byte[32], 0);

  private static GenesisStakingReplay seeded(LedgerState ledger) {
    GenesisStakingReplay replay =
        new GenesisStakingReplay(ledger, new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    replay.enableRatify(new byte[] {(byte) 0x80}, Map.of(), Ratio.ZERO, 6L, 4L);
    return replay;
  }

  @Test
  void anEnactedLifetimeIsTheOneTheRatifyExpiryUses() {
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = seeded(ledger);
    byte[] update = new CborWriter().writeMapHeader(1).writeUInt(29).writeUInt(9).toByteArray();
    replay.settleEnacted(
        List.of(ID),
        List.of(new GovAction.ParameterChange(Optional.empty(), update, Optional.empty())));
    assertEquals(9L, replay.ratifyExpiryLifetime());
  }

  @Test
  void withNothingEnactedTheSeededLifetimeStands() {
    GenesisStakingReplay replay = seeded(new LedgerState());
    assertEquals(6L, replay.ratifyExpiryLifetime());
  }
}
