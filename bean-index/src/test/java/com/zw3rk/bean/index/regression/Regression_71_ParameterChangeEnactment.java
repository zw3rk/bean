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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.GovernanceStateTracker;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.RatifyEnactment;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure;
import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.TxGovernance;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeMember;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * Regression for task&nbsp;#71 — the bean-index {@link LedgerAccountingProjection} must enact a
 * ratified Conway {@code ParameterChange} at the epoch boundary through the <b>production wiring
 * seam</b> ({@link RatifyEnactment#fromIndexState}, which assembles the per-epoch inputs via {@code
 * BeanRatifyInputs.assemble} from the index's own folded state) so {@code
 * ScanNetworkApi.protocolParameters()} serves the CURRENT enacted value — fixing #59's from-genesis
 * residual where later-era pparams stayed frozen at the seed. Before #71 the boundary tick
 * delegated to {@code LedgerState.tickEpoch} with no enactment, so a tabled+ratified
 * ParameterChange never moved the served pparams.
 *
 * <p>Synthetic ground truth: a Conway <b>bootstrap</b> (PV9) {@code ParameterChange} touching a
 * non-security economic param ({@code keyDeposit}, key 5) is enactable by the committee alone (the
 * DRep gate is waived and non-voting SPOs abstain in bootstrap), so an EMPTY vote-delegation graph
 * + empty accounting stake still ratify it — exercising {@code BeanRatifyInputs.assemble}
 * end-to-end with only the caller's best-effort committee. The enacted {@code keyDeposit} is known
 * by construction; under enforce the served value must become it, and monitor-only must leave it
 * exact.
 */
final class Regression_71_ParameterChangeEnactment {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long EPOCH = 100;
  private static final LongUnaryOperator EPOCH_OF = slot -> slot / EPOCH;

  private static final long SEED_KEY_DEPOSIT = 5L; // idx 5 in the seed array (writeUInt(i))
  private static final long ENACTED_KEY_DEPOSIT = 7_000_000L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A PV9 (bootstrap) 24-field pparams array; idx 5 = keyDeposit, idx 22/23 = ½ thresholds. */
  private static byte[] pparams9() {
    CborWriter w = new CborWriter().writeArrayHeader(24);
    for (int i = 0; i < 24; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(9).writeUInt(0); // protocol_version: bootstrap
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

  /** A GovState tabling a keyDeposit (key 5) ParameterChange, approved by one committee member. */
  private static GovState tabledKeyDepositChange(byte[] txId, byte[] ccHot) {
    GovActionId id = new GovActionId(txId, 0);
    byte[] ppu =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeUInt(ENACTED_KEY_DEPOSIT)
            .toByteArray();
    GovAction change = new GovAction.ParameterChange(Optional.empty(), ppu, Optional.empty());
    return GovState.EMPTY
        .applyTx(
            txId,
            new TxGovernance(
                List.of(new ProposalProcedure(0L, filled(28, 0xE0), change)), Map.of()))
        .applyTx(
            filled(32, 0x04),
            new TxGovernance(
                List.of(), Map.of(new Voter(Role.CC_HOT_KEY, ccHot), Map.of(id, Vote.YES))));
  }

  private static LedgerState seededLedgerAt(long epoch) {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, epoch);
    ls.seedPots(new Pots(1_000L, 2_000L, 0L));
    return ls;
  }

  private static IngestBlock block(long slot, int hashByte, long blockNo) {
    return new IngestBlock(
        new IndexPoint(slot, filled(32, hashByte)),
        blockNo,
        List.<ConwayBlockBody.BlockTransaction>of(),
        9,
        0);
  }

  /**
   * Wire a projection with the #71 enactment through the production {@code fromIndexState} seam.
   */
  private static LedgerAccountingProjection wire(boolean enforce) {
    byte[] seed = pparams9();
    byte[] ccHot = filled(28, 0xC1);
    GovState gov = tabledKeyDepositChange(filled(32, 0x03), ccHot);
    LedgerAccountingProjection p =
        new LedgerAccountingProjection(seededLedgerAt(300), EPOCH_OF, MAX_SUPPLY, 8)
            .withProtocolParams(SnapshotLoader.protocolParamsFromArray(seed))
            .withRawProtocolParams(seed);
    CommitteeState committee =
        new CommitteeState(
            List.of(new CommitteeMember(Optional.of(Credential.keyHash(ccHot)), true)),
            Ratio.of(1, 2),
            true,
            true);
    RatifyEnactment enactment =
        RatifyEnactment.fromIndexState(
            () -> gov,
            GovRelation.ROOT,
            new GovernanceStateTracker(), // empty vote-delegation graph
            p,
            Set.<Credential>of(), // no registered DReps
            c -> false, // none expired
            committee,
            actionId -> 1_000L, // expires well after the boundary epoch
            enforce);
    return p.withRatifyEnactment(enactment);
  }

  @Test
  void enforceServesTheEnactedKeyDepositAfterTheBoundary() {
    LedgerAccountingProjection p = wire(true);
    assertEquals(
        SEED_KEY_DEPOSIT, p.protocolParams().orElseThrow().keyDeposit(), "seed keyDeposit");

    p.apply(block(30_000, 0xA1, 1)); // epoch 300, no boundary
    p.apply(block(30_100, 0xB1, 2)); // enters epoch 301 → RATIFY/ENACT runs

    assertEquals(301L, p.currentEpoch(), "boundary ticked");
    assertEquals(
        ENACTED_KEY_DEPOSIT,
        p.protocolParams().orElseThrow().keyDeposit(),
        "the committee-ratified keyDeposit is now the served value (BeanRatifyInputs.assemble"
            + " seam)");
  }

  @Test
  void monitorOnlyLeavesTheServedKeyDepositUnchanged() {
    LedgerAccountingProjection p = wire(false);
    byte[] rawBefore = p.rawProtocolParams().orElseThrow();

    p.apply(block(30_000, 0xA1, 1));
    p.apply(block(30_100, 0xB1, 2)); // cross the boundary in monitor-only mode

    assertEquals(301L, p.currentEpoch(), "boundary ticked");
    assertEquals(
        SEED_KEY_DEPOSIT,
        p.protocolParams().orElseThrow().keyDeposit(),
        "monitor-only leaves the served keyDeposit at the seed value");
    assertArrayEquals(
        rawBefore, p.rawProtocolParams().orElseThrow(), "the raw pparams array is byte-exact");
  }
}
