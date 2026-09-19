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
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * <b>L-RAT</b> — a throw while <em>applying</em> an enactment must not silently cost the boundary.
 *
 * <p>{@code GovernanceEnactor} fires exactly once, entering {@code bootstrapEpoch + 1}. Its
 * {@code applyBlock} caught every {@code RuntimeException} and set {@code enacted = true} in the
 * handler, so the boundary was consumed by the failure. That is the wrong call for the half of the
 * window that matters: {@code runEnactment} computes the RATIFY outcome and <em>then</em> writes it
 * through the {@code enact} consumer, which fans into the served pparams, the {@link
 * com.zw3rk.bean.ledger.conway.BlockValidator} and the mempool. A throw from that consumer —
 * any one of those three consumers failing — meant a ParameterChange that RATIFY had genuinely
 * enacted never reached any of them, and never would, because the one boundary was already marked
 * done. The only trace was a single WARNING.
 *
 * <p>The enactor now retries the boundary on the following blocks and abandons it only after a
 * bounded number of attempts, so a transient failure costs a block rather than the enactment.
 */
final class Regression_lrat_enactor_retries_a_failed_boundary {

  private static final long BOOTSTRAP_EPOCH = 2;
  private static final EpochSchedule EPOCHS = new EpochSchedule(100, 0, 0, 100);

  /** (−) A throw while applying must leave the boundary armed, and the retry must enact. */
  @Test
  void anApplyTimeThrowDoesNotConsumeTheBoundary() {
    Fixture f = new Fixture();
    // The first apply throws (a consumer is momentarily unavailable); later applies succeed.
    int[] applyAttempts = {0};
    GovernanceEnactor enactor =
        f.enactor(
            pparams -> {
              if (applyAttempts[0]++ == 0) {
                throw new IllegalStateException("served pparams consumer momentarily unavailable");
              }
              f.served[0] = pparams;
            });

    enactor.applyBlock(point(300), new byte[0]); // boundary reached; apply throws
    assertEquals(
        10,
        Enact.protocolVersionOf(f.served[0]).major(),
        "the failed apply must not have written anything");

    enactor.applyBlock(point(301), new byte[0]); // next block: the boundary must be retried

    assertEquals(
        2, applyAttempts[0], "the boundary must be retried on the next block, not abandoned");
    assertEquals(
        11,
        Enact.protocolVersionOf(f.served[0]).major(),
        "the retry must enact the HardForkInitiation the first attempt computed and lost —"
            + " marking the boundary done inside the catch dropped it permanently");
  }

  /** (+) A persistently failing boundary is still abandoned, so the follow loop never hot-loops. */
  @Test
  void aPersistentFailureIsAbandonedAndCounted() {
    Fixture f = new Fixture();
    int[] applyAttempts = {0};
    GovernanceEnactor enactor =
        f.enactor(
            pparams -> {
              applyAttempts[0]++;
              throw new IllegalStateException("persistently unavailable");
            });

    for (int block = 0; block < 40; block++) {
      enactor.applyBlock(point(300 + block), new byte[0]);
    }

    assertTrue(
        applyAttempts[0] < 40,
        "a persistent failure must stop being retried, or every block pays for it: "
            + applyAttempts[0]);
    assertEquals(
        1,
        enactor.skippedEnactments(),
        "abandoning the boundary must be counted exactly once, so the operator can see it");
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
      return new GovernanceEnactor(
          EPOCHS,
          BOOTSTRAP_EPOCH,
          seed,
          committeeHotAuthorizations,
          1,
          () -> live,
          () -> served[0],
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
