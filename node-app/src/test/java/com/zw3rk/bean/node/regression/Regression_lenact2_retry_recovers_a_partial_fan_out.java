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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepStakeDistribution;
import com.zw3rk.bean.ledger.conway.DelegationCerts.DRep;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.SnapshotGovState;
import com.zw3rk.bean.node.GovernanceEnactor;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>L-ENACT2</b> — the L-RAT retry must recover a <em>partial</em> fan-out.
 *
 * <p>The production enact consumer fans one enacted pparams blob into several consumers: the
 * N2C-served state, the block validator, the mempool and the reward-parameter stage. The served
 * state is also where the enactor reads its {@code before} pparams from. When the served write
 * succeeded and a later consumer threw, the retry recomputed the outcome against the
 * <em>already-updated</em> served blob; the pparam apply is absolute, so the outcome equalled
 * {@code before}, the consumer was never invoked again, and the boundary was marked done. The node
 * then served one pparam set while validating blocks and admitting transactions under another —
 * the Preview e1330 govActionDeposit false-reject shape — and reported success.
 *
 * <p>The enactor now latches the outcome RATIFY computed for the boundary and retries the
 * <em>apply</em> of that outcome, so every consumer receives it or the boundary stays armed.
 */
final class Regression_lenact2_retry_recovers_a_partial_fan_out {

  private static final long BOOTSTRAP_EPOCH = 2;
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);

  /** (−) Served written, validator threw: the retry must still reach the validator. */
  @Test
  void aConsumerThatThrewAfterTheServedWriteStillReceivesTheEnactment() {
    Fixture f = new Fixture();
    byte[][] validator = {pparams(10)};
    int[] validatorCalls = {0};
    GovernanceEnactor enactor =
        f.enactor(
            pparams -> {
              f.served[0] = pparams; // the served blob first, as FullNodeMain's fan-out did
              if (validatorCalls[0]++ == 0) {
                throw new IllegalStateException("validator refresh momentarily failed");
              }
              validator[0] = pparams;
            });

    enactor.applyBlock(point(300), new byte[0]); // boundary: served updated, validator threw
    assertEquals(
        11, Enact.protocolVersionOf(f.served[0]).major(), "precondition: partial fan-out");
    assertEquals(
        10, Enact.protocolVersionOf(validator[0]).major(), "precondition: partial fan-out");

    enactor.applyBlock(point(301), new byte[0]); // retry

    assertEquals(
        2,
        validatorCalls[0],
        "the retry must re-apply the latched outcome — recomputing it against the already-updated"
            + " served blob yields outcome == before, so the consumer was never re-invoked");
    assertEquals(
        11,
        Enact.protocolVersionOf(validator[0]).major(),
        "the validator must end on the enacted pparams, not the snapshot's");
    assertEquals(0, enactor.skippedEnactments(), "a recovered boundary is not a skipped one");
  }

  /** (+) A full, first-time fan-out is applied exactly once — the latch never re-applies it. */
  @Test
  void aSuccessfulFanOutIsAppliedExactlyOnce() {
    Fixture f = new Fixture();
    int[] calls = {0};
    GovernanceEnactor enactor =
        f.enactor(
            pparams -> {
              calls[0]++;
              f.served[0] = pparams;
            });
    for (int block = 0; block < 5; block++) {
      enactor.applyBlock(point(300 + block), new byte[0]);
    }
    assertEquals(1, calls[0], "the boundary is done once every consumer took the outcome");
    assertEquals(11, Enact.protocolVersionOf(f.served[0]).major());
  }

  /**
   * (+) A throw while COMPUTING the outcome (before anything is latched) is still retried against
   * fresh inputs, as under L-RAT.
   */
  @Test
  void aComputeTimeThrowIsRetriedFromScratch() {
    Fixture f = new Fixture();
    boolean[] unreadable = {true};
    GovernanceEnactor enactor =
        f.enactor(
            () -> {
              if (unreadable[0]) {
                unreadable[0] = false;
                throw new IllegalStateException("served pparams momentarily unreadable");
              }
              return f.served[0];
            },
            pparams -> f.served[0] = pparams);
    enactor.applyBlock(point(300), new byte[0]);
    assertEquals(10, Enact.protocolVersionOf(f.served[0]).major());
    enactor.applyBlock(point(301), new byte[0]);
    assertEquals(11, Enact.protocolVersionOf(f.served[0]).major());
  }

  // ---- fixture ---------------------------------------------------------------------------------

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, new byte[32]);
  }

  /** A seed whose single HardForkInitiation (PV 11) has unanimous Yes votes and will ratify. */
  private static final class Fixture {
    final byte[][] served = {pparams(10)};
    private final SnapshotGovState seed;
    private final Map<Credential, Optional<Credential>> committeeHotAuthorizations;
    private final GovState live;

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
      live = GovState.seeded(Map.of(hfId, hfProc), Map.of(hfId, perVoter));

      seed =
          new SnapshotGovState(
              GovState.EMPTY,
              Map.of(cold, 1000L),
              Ratio.of(1, 2),
              Map.of(hfId, 1000L),
              List.of(Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty()),
              new DRepStakeDistribution(Map.of(new DRep.Credentialed(drep), 100L)),
              Map.of(drep, 1000L),
              Map.of(pool, 100L));
    }

    GovernanceEnactor enactor(java.util.function.Consumer<byte[]> enact) {
      return enactor(() -> served[0], enact);
    }

    GovernanceEnactor enactor(
        java.util.function.Supplier<byte[]> current, java.util.function.Consumer<byte[]> enact) {
      return new GovernanceEnactor(
          EPOCHS,
          BOOTSTRAP_EPOCH,
          seed,
          committeeHotAuthorizations,
          1,
          () -> live,
          current,
          () -> 0L, // no treasury pot: this fixture ratifies a hard fork, not a withdrawal
          enact);
    }
  }

  private static Credential key(byte b) {
    byte[] h = new byte[28];
    java.util.Arrays.fill(h, b);
    return Credential.keyHash(h);
  }

  /** A 31-field Conway PParams array: idx 12 = [major,0]; idx 22/23 = all-½ thresholds. */
  private static byte[] pparams(int major) {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(major).writeUInt(0);
      } else if (i == 22) {
        w.writeArrayHeader(5);
        for (int k = 0; k < 5; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else if (i == 23) {
        w.writeArrayHeader(10);
        for (int k = 0; k < 10; k++) {
          w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(2);
        }
      } else {
        w.writeUInt(i);
      }
    }
    return w.toByteArray();
  }
}
