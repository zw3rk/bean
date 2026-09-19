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
 * Drives the epoch-boundary enactment trigger: it fires exactly once, at the first boundary after
 * bootstrap, and writes the enacted pparams through; before the boundary nothing changes; and any
 * failure is swallowed so the follow loop is never stalled (a wedged follower is worse than a stale
 * served pparams). The ratification engine itself is exercised against real distributions in {@code
 * ledger-conway}'s {@code GovStateProbeTest}; this is the trigger mechanics, hermetic.
 */
final class GovernanceEnactorTest {

  // A simple slot→epoch schedule: 100-slot epochs from genesis (epochOf(slot) = slot / 100).
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);
  private static final long BOOTSTRAP_EPOCH = 2; // boundary fires entering epoch 3 (slot 300)

  @Test
  void enactsAHardForkOnceAtTheBoundary() {
    Fixture f = new Fixture();

    // A block within the bootstrap epoch (slot 250 -> epoch 2): before the boundary, no change.
    f.enactor.applyBlock(point(250), new byte[0]);
    assertEquals(
        10, Enact.protocolVersionOf(f.served[0]).major(), "served PV unchanged before fork");

    // The first block of the next epoch (slot 300 -> epoch 3): the hard fork ratifies and enacts.
    f.enactor.applyBlock(point(300), new byte[0]);
    assertEquals(11, Enact.protocolVersionOf(f.served[0]).major(), "served PV enacted to 11");

    // Subsequent blocks do not re-run (fires once); the served pparams stay at the enacted value.
    byte[] afterFirst = f.served[0];
    f.enactor.applyBlock(point(450), new byte[0]);
    assertEquals(afterFirst, f.served[0], "no second enactment");
  }

  @Test
  void defensiveFailureLeavesServedPParamsUnchangedAndNeverThrows() {
    Fixture f = new Fixture();
    // A served-pparams supplier that throws — the enactment must be caught, not propagated.
    GovernanceEnactor enactor =
        new GovernanceEnactor(
            EPOCHS,
            BOOTSTRAP_EPOCH,
            f.seed,
            f.committeeHotAuthorizations,
            1,
            f.liveGovState,
            () -> {
              throw new IllegalStateException("served pparams unavailable");
            },
            () -> 0L, // L-RAT: no treasury pot in this fixture
            pp -> f.served[0] = pp);
    // Does not throw out of the follow loop.
    enactor.applyBlock(point(300), new byte[0]);
    // The served pparams (held elsewhere) are untouched — degraded to the bootstrap value.
    assertEquals(
        10, Enact.protocolVersionOf(f.served[0]).major(), "served PV unchanged on failure");
  }

  @Test
  void noProposalsMeansNoChange() {
    Fixture f = new Fixture();
    GovernanceEnactor enactor =
        new GovernanceEnactor(
            EPOCHS,
            BOOTSTRAP_EPOCH,
            f.seed,
            f.committeeHotAuthorizations,
            1,
            () -> GovState.EMPTY,
            () -> f.served[0],
            () -> 0L, // L-RAT: no treasury pot in this fixture
            pp -> f.served[0] = pp);
    enactor.applyBlock(point(300), new byte[0]);
    assertEquals(10, Enact.protocolVersionOf(f.served[0]).major(), "no proposals -> no enactment");
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, new byte[32]);
  }

  /** The synthetic seed + a HardForkInitiation proposal with unanimous Yes votes, set to ratify. */
  private static final class Fixture {
    final byte[][] served = {pparams(10)};
    final SnapshotGovState seed;
    final Map<Credential, Optional<Credential>> committeeHotAuthorizations;
    final java.util.function.Supplier<GovState> liveGovState;
    final GovernanceEnactor enactor;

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
              () -> served[0],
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
