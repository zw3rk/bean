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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * ZD159: a rollback below the boundary re-arms the enactor, but the one-shot retry budget
 * ({@code failedAttempts}) was never reset, so a boundary re-crossed after 7 earlier failures was
 * abandoned on its first new failure. The budget is now restored with the re-arm.
 */
final class Regression_zd159_enactor_retry_budget_resets_on_rearm {

  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP_EPOCH = 2;

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, new byte[32]);
  }

  @Test
  void aReCrossedBoundaryGetsAFreshRetryBudget() {
    Fixture f = new Fixture();
    f.failing = true;
    for (long slot = 300; slot < 307; slot++) { // 7 failures: one short of abandonment
      f.enactor.applyBlock(point(slot), new byte[0]);
    }
    f.enactor.rollbackTo(point(250)); // re-arm: the boundary will be re-crossed
    f.enactor.applyBlock(point(310), new byte[0]); // one new failure
    assertEquals(0L, f.enactor.skippedEnactments(), "one new failure must not abandon");
    f.failing = false;
    f.enactor.applyBlock(point(311), new byte[0]); // the retry succeeds
    assertEquals(11, Enact.protocolVersionOf(f.served[0]).major(), "the retry enacted the fork");
  }

  @Test
  void persistentFailureStillAbandonsAfterTheFullBudget() {
    Fixture f = new Fixture();
    f.failing = true;
    for (long slot = 300; slot < 308; slot++) { // 8 failures
      f.enactor.applyBlock(point(slot), new byte[0]);
    }
    assertEquals(1L, f.enactor.skippedEnactments());
  }

  /** The synthetic seed + a HardForkInitiation proposal with unanimous Yes votes, set to ratify. */
  private static final class Fixture {
    final byte[][] served = {pparams(10)};
    final SnapshotGovState seed;
    final Map<Credential, Optional<Credential>> committeeHotAuthorizations;
    final java.util.function.Supplier<GovState> liveGovState;
    final GovernanceEnactor enactor;
    boolean failing;

    Fixture() {
      Credential cold = key((byte) 1);
      Credential hot = key((byte) 2);
      Credential drep = key((byte) 3);
      Credential pool = key((byte) 4);
      committeeHotAuthorizations = Map.of(cold, Optional.of(hot));

      GovActionId hfId = new GovActionId(new byte[32], 0);
      ProposalProcedure hfProc =
          new ProposalProcedure(
              0,
              new byte[0],
              new GovAction.HardForkInitiation(Optional.empty(), new ProtocolVersion(11, 0)));
      Map<Voter, Vote> perVoter = new LinkedHashMap<>();
      perVoter.put(new Voter(Role.CC_HOT_KEY, hot.hash()), Vote.YES);
      perVoter.put(new Voter(Role.DREP_KEY, drep.hash()), Vote.YES);
      perVoter.put(new Voter(Role.POOL_KEY, pool.hash()), Vote.YES);
      GovState live = GovState.seeded(Map.of(hfId, hfProc), Map.of(hfId, perVoter));
      liveGovState = () -> live;

      seed =
          new SnapshotGovState(
              GovState.EMPTY, // unused by the enactor (it uses the live gov-state)
              Map.of(cold, 1000L), // committee member, term 1000 (active at epoch 3)
              Ratio.of(1, 2), // committee quorum 1/2
              Map.of(hfId, 1000L), // expiry far out
              List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
              new DRepStakeDistribution(Map.of(new DRep.Credentialed(drep), 100L)),
              Map.of(drep, 1000L), // DRep expiry far out
              Map.of(pool, 100L)); // one pool with stake

      enactor =
          new GovernanceEnactor(
              EPOCHS,
              BOOTSTRAP_EPOCH,
              seed,
              committeeHotAuthorizations,
              1, // committee_min_size
              liveGovState,
              () -> {
                if (failing) {
                  throw new IllegalStateException("served pparams unavailable");
                }
                return served[0];
              },
              () -> 0L, // L-RAT: no treasury pot in this fixture
              pp -> served[0] = pp);
    }
  }

  private static Credential key(byte b) {
    byte[] h = new byte[28];
    java.util.Arrays.fill(h, b);
    return Credential.keyHash(h);
  }

  /**
   * A minimal Conway PParams positional array: protocol version [major, 0] at index 12, the pool
   * (5) and DRep (10) voting thresholds at indices 22/23 each a 1/2 unit-interval, the rest zero.
   * Enough for the threshold decode + a HardForkInitiation enactment.
   */
  private static byte[] pparams(long major) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          unitInterval(w);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          unitInterval(w);
        }
      } else {
        w.writeUInt(0);
      }
    }
    return w.toByteArray();
  }

  private static void unitInterval(CborWriter w) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
  }
}
