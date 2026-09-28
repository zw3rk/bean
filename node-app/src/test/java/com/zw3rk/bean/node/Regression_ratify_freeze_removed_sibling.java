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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * A sibling removed by an enactment is the same id the freeze prunes. Its deposit returns at that
 * boundary once, and the pulser the next boundary ratifies does not contain it.
 *
 * <p>From-genesis Conway entry installs an empty pulser ({@code Translation.hs:71-83}), so epoch-0
 * votes enact at epoch 2. The removal boundary is that second crossing, not the first.
 */
final class Regression_ratify_freeze_removed_sibling {

  private static final long EPOCH_LENGTH = 86_400L;
  private static final long TREASURY = 1_000L;
  private static final long DEPOSIT_A = 1_000L;
  private static final long DEPOSIT_B = 2_000L;
  private static final long DEPOSIT_E = 5_000L;
  private static final long EXPIRES_AFTER = 100L;
  private static final long DREP_STAKE = 1_000_000L;

  private static final byte[] CC_COLD = filled(28, 0xC0);
  private static final byte[] CC_HOT = filled(28, 0xC1);
  private static final byte[] DREP = filled(28, 0xD0);
  private static final byte[] DREP_DELEGATOR = filled(28, 0xD1);
  private static final byte[] STAKE_A = filled(28, 0x11);
  private static final byte[] STAKE_B = filled(28, 0x22);
  private static final byte[] STAKE_E = filled(28, 0x55);
  private static final byte[] POOL = filled(28, 0x99);
  private static final Credential CRED_A = Credential.keyHash(STAKE_A);
  private static final Credential CRED_B = Credential.keyHash(STAKE_B);
  private static final Credential CRED_E = Credential.keyHash(STAKE_E);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  private static byte[] rewardAccount(byte[] stake) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(stake, 0, a, 1, 28);
    return a;
  }

  private static ConwayGenesis conwayGenesis() {
    return ConwayGenesis.parse(
        """
        {
          "poolVotingThresholds": {
            "motionNoConfidence": 0, "committeeNormal": 0, "committeeNoConfidence": 0,
            "hardForkInitiation": 0, "ppSecurityGroup": 0
          },
          "dRepVotingThresholds": {
            "motionNoConfidence": 0, "committeeNormal": 0, "committeeNoConfidence": 0,
            "updateToConstitution": 0, "hardForkInitiation": 0, "ppNetworkGroup": 0,
            "ppEconomicGroup": 0, "ppTechnicalGroup": 0, "ppGovGroup": 1,
            "treasuryWithdrawal": 0
          },
          "committeeMinSize": 1,
          "committeeMaxTermLength": 1000,
          "govActionLifetime": 100,
          "govActionDeposit": 100000000000,
          "dRepDeposit": 2000000,
          "dRepActivity": 100,
          "committee": {
            "members": { "keyHash-%s": 1000 },
            "threshold": { "numerator": 1, "denominator": 1 }
          }
        }
        """
            .formatted(java.util.HexFormat.of().formatHex(CC_COLD)));
  }

  private static byte[] certsBody() {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(3);
    w.writeArrayHeader(3).writeUInt(14);
    credential(w, CC_COLD);
    credential(w, CC_HOT);
    w.writeArrayHeader(4).writeUInt(16);
    credential(w, DREP);
    w.writeUInt(2_000_000L).writeNull();
    w.writeArrayHeader(3).writeUInt(9);
    credential(w, DREP_DELEGATOR);
    credential(w, DREP);
    return w.toByteArray();
  }

  private static byte[] parameterChange(long deposit, byte[] returnStake) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(rewardAccount(returnStake))
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeNull()
        .writeMapHeader(1)
        .writeUInt(29)
        .writeUInt(50)
        .writeNull()
        .writeArrayHeader(2)
        .writeBytes(filled(8, 1))
        .writeBytes(filled(32, 2));
    return w.toByteArray();
  }

  private static byte[] votesBody(Governance.GovActionId action) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(19).writeMapHeader(2);
    voteFor(w, 0, CC_HOT, action);
    voteFor(w, 2, DREP, action);
    return w.toByteArray();
  }

  private static void voteFor(CborWriter w, int role, byte[] hash, Governance.GovActionId action) {
    w.writeArrayHeader(2).writeUInt(role).writeBytes(hash);
    w.writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(action.txId())
        .writeUInt(action.index())
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeNull();
  }

  private static byte[] standaloneTx(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Governance.ProposalProcedure tracked(long deposit, byte[] returnStake) {
    return new Governance.ProposalProcedure(
        deposit, rewardAccount(returnStake), new Governance.GovAction.InfoAction());
  }

  private static final class Actions {
    final byte[] bodyA;
    final byte[] bodyB;
    final byte[] bodyE;
    final Governance.GovActionId a;
    final Governance.GovActionId b;
    final Governance.GovActionId e;

    Actions() {
      bodyA = parameterChange(DEPOSIT_A, STAKE_A);
      bodyB = parameterChange(DEPOSIT_B, STAKE_B);
      bodyE = parameterChange(DEPOSIT_E, STAKE_E);
      a = new Governance.GovActionId(ConwayTx.txId(bodyA), 0);
      b = new Governance.GovActionId(ConwayTx.txId(bodyB), 0);
      e = new Governance.GovActionId(ConwayTx.txId(bodyE), 0);
    }
  }

  private static LedgerState ledger(LeiosPrototype prototype, Actions actions) {
    LedgerState ls = new LedgerState();
    ls.setLeiosPrototype(prototype);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedPots(new Pots(TREASURY, 0L, 0L));
    ls.seedDelegations(new HashMap<>(Map.of(CRED_A, POOL, CRED_B, POOL, CRED_E, POOL)));
    ls.seedRewards(Map.of(Credential.keyHash(DREP_DELEGATOR), DREP_STAKE));
    ls.seedProposalDeposits(
        Map.of(
            actions.a, tracked(DEPOSIT_A, STAKE_A),
            actions.b, tracked(DEPOSIT_B, STAKE_B)),
        Map.of(actions.a, EXPIRES_AFTER, actions.b, EXPIRES_AFTER));
    return ls;
  }

  private static FullNodeMain.GovernanceWiring fromGenesisGovernance(LedgerStateTracker tracker) {
    return FullNodeMain.buildGovernance(
        null,
        null,
        "preview",
        new LedgerPoint(0L, filled(32, 0)),
        false,
        new NoUtxo(),
        Optional.empty(),
        null,
        null,
        () -> tracker.ledgerState().pots().map(Pots::treasury).orElse(0L),
        Optional.of(conwayGenesis()),
        Optional.empty());
  }

  private static void cross(LedgerStateTracker tracker, RatifyMonitor monitor, long slot, byte[] parent) {
    var block =
        SyntheticLeiosBlocks.v2Block(slot, slot, parent, null, false, null, List.of());
    LedgerPoint at = new LedgerPoint(slot, block.headerHash());
    tracker.applyBlock(at, block.block());
    monitor.applyBlock(at, block.block());
  }

  /** Epoch-0 proposals. The empty era-entry pulser makes epoch 1 enact nothing. */
  @Test
  void siblingDepositReturnsOnceAndIsAbsentFromTheNextFreeze() {
    Actions actions = new Actions();
    LedgerState ledger = ledger(LeiosPrototype.W36, actions);
    LedgerStateTracker tracker =
        new LedgerStateTracker(ledger, EpochSchedule.forNetwork("preview"));
    var wiring = fromGenesisGovernance(tracker);
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(
            wiring.ratifySeed(), wiring.governanceTracker(), tracker, null, null, null);
    assertNotNull(monitor);

    var block1 = SyntheticLeiosBlocks.v2Block(1, 10L, filled(32, 1), null, false, null, List.of());
    wiring
        .governanceTracker()
        .applyBlock(
            new LedgerPoint(10L, block1.headerHash()),
            block1.block(),
            List.of(
                standaloneTx(certsBody()),
                standaloneTx(actions.bodyA),
                standaloneTx(actions.bodyB),
                standaloneTx(votesBody(actions.a))));
    GovState gov = wiring.governanceTracker().govState();
    assertTrue(
        gov.idsRemovedByEnactment(List.of(actions.a), List.of()).contains(actions.b),
        "precondition: enacting A drops sibling B");

    cross(tracker, monitor, EPOCH_LENGTH + 5, block1.headerHash());
    assertEquals(0L, ledger.rewardBalanceOf(CRED_B), "epoch 1 consumes the empty era-entry pulser");
    assertTrue(
        monitor.frozenProposalIds(1).contains(actions.b),
        "precondition: the pulser epoch 2 ratifies still contains B");

    cross(tracker, monitor, 2 * EPOCH_LENGTH + 5, block1.headerHash());
    assertEquals(DEPOSIT_A, ledger.rewardBalanceOf(CRED_A), "A is returned at the enactment boundary");
    assertEquals(DEPOSIT_B, ledger.rewardBalanceOf(CRED_B), "B is returned at that same boundary");
    assertFalse(
        monitor.frozenProposalIds(2).contains(actions.b),
        "B is absent from the freeze the next boundary ratifies");
    assertFalse(
        monitor.frozenProposalIds(2).contains(actions.a),
        "A is absent from that same freeze");

    cross(tracker, monitor, 3 * EPOCH_LENGTH + 5, block1.headerHash());
    assertEquals(DEPOSIT_A, ledger.rewardBalanceOf(CRED_A), "the next boundary does not pay A again");
    assertEquals(DEPOSIT_B, ledger.rewardBalanceOf(CRED_B), "the next boundary does not pay B again");
  }

  /**
   * A sibling that appears in the live gov only after the pre-block capture is not part of the
   * frozen removal set, so its deposit stays tracked.
   */
  @Test
  void siblingFoldedAfterTheCaptureIsNotReturnedWithTheFreeze() {
    Actions actions = new Actions();
    LedgerState ledger = ledger(LeiosPrototype.W36, actions);
    LedgerStateTracker tracker =
        new LedgerStateTracker(ledger, EpochSchedule.forNetwork("preview"));
    var wiring = fromGenesisGovernance(tracker);
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(
            wiring.ratifySeed(), wiring.governanceTracker(), tracker, null, null, null);
    assertNotNull(monitor);

    var block1 = SyntheticLeiosBlocks.v2Block(1, 10L, filled(32, 1), null, false, null, List.of());
    wiring
        .governanceTracker()
        .applyBlock(
            new LedgerPoint(10L, block1.headerHash()),
            block1.block(),
            List.of(
                standaloneTx(certsBody()),
                standaloneTx(actions.bodyA),
                standaloneTx(actions.bodyB),
                standaloneTx(votesBody(actions.a))));
    cross(tracker, monitor, EPOCH_LENGTH + 5, block1.headerHash());

    long removalSlot = 2 * EPOCH_LENGTH + 5;
    monitor.captureGovernanceBeforeCrossingBlock(2);
    var late =
        SyntheticLeiosBlocks.v2Block(8, removalSlot - 1, block1.headerHash(), null, false, null, List.of());
    wiring
        .governanceTracker()
        .applyBlock(
            new LedgerPoint(removalSlot - 1, late.headerHash()),
            late.block(),
            List.of(standaloneTx(actions.bodyE)));
    ledger.seedProposalDeposits(
        Map.of(actions.e, tracked(DEPOSIT_E, STAKE_E)), Map.of(actions.e, EXPIRES_AFTER));
    assertTrue(
        wiring.governanceTracker().govState().tabledProposals().containsKey(actions.e),
        "precondition: E is live, and it was not in the captured freeze");

    cross(tracker, monitor, removalSlot, late.headerHash());
    assertEquals(DEPOSIT_B, ledger.rewardBalanceOf(CRED_B), "B, in the freeze, is returned");
    assertEquals(
        0L,
        ledger.rewardBalanceOf(CRED_E),
        "E was folded after the capture, so it is not in the set the freeze prunes");
    assertFalse(monitor.frozenProposalIds(2).contains(actions.b));
    assertFalse(monitor.frozenProposalIds(2).contains(actions.e));
  }

  private static final class NoUtxo implements LiveUtxo {
    private UnsupportedOperationException unused(String what) {
      return new UnsupportedOperationException(
          "buildGovernance must not touch the UTxO view (" + what + ")");
    }

    @Override
    public Map<Transaction.Input, com.zw3rk.bean.ledger.conway.UtxoEntry> liveView() {
      throw unused("liveView");
    }

    @Override
    public void forEachLiveOutput(LiveOutputVisitor visitor) {
      throw unused("forEachLiveOutput");
    }

    @Override
    public LedgerPoint currentPoint() {
      return null;
    }

    @Override
    public void attachBaseStore(RawUtxoStore base) {
      throw unused("attachBaseStore");
    }

    @Override
    public void persist() {
      throw unused("persist");
    }

    @Override
    public void reset(LedgerPoint base) {
      throw unused("reset");
    }

    @Override
    public byte[] byTxIn(byte[] txInSetCbor) {
      throw unused("byTxIn");
    }

    @Override
    public byte[] byAddress(byte[] addressSetCbor) {
      throw unused("byAddress");
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      throw unused("applyBlock");
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      throw unused("rollbackTo");
    }
  }
}
