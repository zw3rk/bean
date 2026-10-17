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
 * Deposits of proposals {@code proposalsApplyEnactment} drops because a competitor enacted
 * ({@code removedDueToEnactment}) return at that removal boundary, on both epoch orders.
 *
 * <p>Upstream ({@code a8202cd7f3}) returns {@code expired ∪ enacted ∪ removedDueToEnactment} in
 * one step: Conway {@code Rules/Epoch.hs:331-333} after SNAP ({@code :289}) and before {@code
 * utxosDeposited} ({@code :357}); Dijkstra {@code Rules/Epoch.hs:191-193} before both the
 * obligation update ({@code :214}) and SNAP ({@code :231}). Bean already returns the enacted id
 * and, later, whatever is still tracked when its own lifetime ends. A sibling, and a descendant
 * of that sibling, stayed tracked until that later boundary, so the return account's stake was
 * low for up to {@code govActionLifetime} epochs and the expiry credit landed at the wrong
 * boundary.
 *
 * <p>The fixture is the from-genesis boot wiring ({@code buildGovernance} → {@code
 * buildRatifyMonitor}), not a direct {@code returnEnactedProposalDeposits} call. A is enacted. B
 * has the same purpose and the same parent, so it is removed with A. C chains off B, so it is
 * removed with B. D is another sibling whose return account is not registered.
 */
final class Regression_removed_due_to_enactment_deposit {

  private static final long EPOCH_LENGTH = 86_400L;
  private static final long TREASURY = 1_000L;
  private static final long DEPOSIT_A = 1_000L;
  private static final long DEPOSIT_B = 2_000L;
  private static final long DEPOSIT_C = 3_000L;
  private static final long DEPOSIT_D = 4_000L;
  /** Registered returns only. D's deposit is unclaimed and must not enter the mark. */
  private static final long RETURNED_STAKE = DEPOSIT_A + DEPOSIT_B + DEPOSIT_C;
  private static final long DREP_STAKE = 1_000_000L;
  /** Far past the two boundaries this fixture crosses. Only an enactment return can pay here. */
  private static final long EXPIRES_AFTER = 100L;

  private static final byte[] CC_COLD = filled(28, 0xC0);
  private static final byte[] CC_HOT = filled(28, 0xC1);
  private static final byte[] DREP = filled(28, 0xD0);
  private static final byte[] DREP_DELEGATOR = filled(28, 0xD1);
  private static final byte[] STAKE_A = filled(28, 0x11);
  private static final byte[] STAKE_B = filled(28, 0x22);
  private static final byte[] STAKE_C = filled(28, 0x33);
  private static final byte[] STAKE_D = filled(28, 0x44);
  private static final byte[] POOL = filled(28, 0x99);
  private static final Credential CRED_A = Credential.keyHash(STAKE_A);
  private static final Credential CRED_B = Credential.keyHash(STAKE_B);
  private static final Credential CRED_C = Credential.keyHash(STAKE_C);
  private static final Credential CRED_D = Credential.keyHash(STAKE_D);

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

  /**
   * A {@code ParameterChange} of {@code govActionLifetime} (governance group, so the DRep gate is
   * the one that binds). {@code prevTxId == null} is the root parent; otherwise the action chains
   * off {@code [prevTxId, 0]}.
   */
  private static byte[] parameterChange(
      long deposit, byte[] returnStake, int lifetime, byte[] prevTxId) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(rewardAccount(returnStake))
        .writeArrayHeader(4)
        .writeUInt(0);
    if (prevTxId == null) {
      w.writeNull();
    } else {
      w.writeArrayHeader(2).writeBytes(prevTxId).writeUInt(0);
    }
    w.writeMapHeader(1)
        .writeUInt(29)
        .writeUInt(lifetime)
        .writeNull()
        .writeArrayHeader(2)
        .writeText("u")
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
    final byte[] bodyC;
    final byte[] bodyD;
    final Governance.GovActionId a;
    final Governance.GovActionId b;
    final Governance.GovActionId c;
    final Governance.GovActionId d;

    Actions() {
      bodyA = parameterChange(DEPOSIT_A, STAKE_A, 50, null);
      bodyB = parameterChange(DEPOSIT_B, STAKE_B, 51, null);
      a = new Governance.GovActionId(ConwayTx.txId(bodyA), 0);
      b = new Governance.GovActionId(ConwayTx.txId(bodyB), 0);
      bodyC = parameterChange(DEPOSIT_C, STAKE_C, 52, b.txId());
      bodyD = parameterChange(DEPOSIT_D, STAKE_D, 53, null);
      c = new Governance.GovActionId(ConwayTx.txId(bodyC), 0);
      d = new Governance.GovActionId(ConwayTx.txId(bodyD), 0);
    }
  }

  private static LedgerState ledger(LeiosPrototype prototype, Actions actions) {
    LedgerState ls = new LedgerState();
    ls.setLeiosPrototype(prototype);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedPots(new Pots(TREASURY, 0L, 0L));
    ls.seedDelegations(new HashMap<>(Map.of(CRED_A, POOL, CRED_B, POOL, CRED_C, POOL)));
    ls.seedRewards(Map.of(Credential.keyHash(DREP_DELEGATOR), DREP_STAKE));
    ls.seedProposalDeposits(
        Map.of(
            actions.a, tracked(DEPOSIT_A, STAKE_A),
            actions.b, tracked(DEPOSIT_B, STAKE_B),
            actions.c, tracked(DEPOSIT_C, STAKE_C),
            actions.d, tracked(DEPOSIT_D, STAKE_D)),
        Map.of(
            actions.a, EXPIRES_AFTER,
            actions.b, EXPIRES_AFTER,
            actions.c, EXPIRES_AFTER,
            actions.d, EXPIRES_AFTER));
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

  /**
   * Fold the four proposals, enact A, then cross one more boundary. From-genesis Conway entry
   * installs an empty pulser ({@code Translation.hs:71-83}, the same rule as the approved
   * LGOVPARAM epoch-2 assertion), so epoch-0 votes enact when entering epoch 2, not epoch 1.
   * The removal mark is the one frozen at that second crossing.
   */
  private Case cross(LeiosPrototype prototype) {
    Actions actions = new Actions();
    LedgerState ledger = ledger(prototype, actions);
    LedgerStateTracker tracker =
        new LedgerStateTracker(ledger, EpochSchedule.forNetwork("preview"));
    var wiring = fromGenesisGovernance(tracker);
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(
            wiring.ratifySeed(), wiring.governanceTracker(), tracker, null, null, null);
    assertNotNull(monitor, "from-genesis boot must arm the monitor that returns deposits");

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
                standaloneTx(actions.bodyC),
                standaloneTx(actions.bodyD),
                standaloneTx(votesBody(actions.a))));

    GovState gov = wiring.governanceTracker().govState();
    assertEquals(
        Optional.of(actions.b),
        gov.proposal(actions.c).orElseThrow().action().prevActionId(),
        "precondition: C chains off the losing sibling B");
    assertEquals(
        Set.of(actions.a, actions.b, actions.c, actions.d),
        gov.idsRemovedByEnactment(List.of(actions.a), List.of()),
        "precondition: enacting A drops A, sibling B, B's child C, and sibling D");
    assertEquals(0L, ledger.rewardBalanceOf(CRED_B), "precondition: B is unpaid before the boundary");

    var block2 =
        SyntheticLeiosBlocks.v2Block(
            2, EPOCH_LENGTH + 5, block1.headerHash(), null, false, null, List.of());
    LedgerPoint at2 = new LedgerPoint(EPOCH_LENGTH + 5, block2.headerHash());
    tracker.applyBlock(at2, block2.block());
    monitor.applyBlock(at2, block2.block());

    var block3 =
        SyntheticLeiosBlocks.v2Block(
            3, 2 * EPOCH_LENGTH + 5, block2.headerHash(), null, false, null, List.of());
    LedgerPoint at3 = new LedgerPoint(2 * EPOCH_LENGTH + 5, block3.headerHash());
    tracker.applyBlock(at3, block3.block());
    long markAtRemoval = ledger.poolDistributionForEpoch(3L).orElseThrow().totalActiveStake();
    monitor.applyBlock(at3, block3.block());

    var block4 =
        SyntheticLeiosBlocks.v2Block(
            4, 3 * EPOCH_LENGTH + 5, block3.headerHash(), null, false, null, List.of());
    LedgerPoint at4 = new LedgerPoint(3 * EPOCH_LENGTH + 5, block4.headerHash());
    tracker.applyBlock(at4, block4.block());
    long markAtNext = ledger.poolDistributionForEpoch(4L).orElseThrow().totalActiveStake();
    monitor.applyBlock(at4, block4.block());

    return new Case(ledger, actions, markAtRemoval, markAtNext);
  }

  private record Case(
      LedgerState ledger, Actions actions, long markAtRemoval, long markAtNext) {}

  /**
   * Balances after the removal boundary, then again after the next boundary and after the
   * lifetime that used to be the only return.
   */
  private static void assertReturnedOnce(Case crossed) {
    LedgerState ledger = crossed.ledger();
    assertEquals(
        DEPOSIT_A,
        ledger.rewardBalanceOf(CRED_A),
        "A's deposit is returned once, at the enactment boundary");
    assertEquals(
        DEPOSIT_B,
        ledger.rewardBalanceOf(CRED_B),
        "B's deposit is returned at the removal boundary, not held until expiry");
    assertEquals(
        DEPOSIT_C,
        ledger.rewardBalanceOf(CRED_C),
        "C, a descendant of the losing action, is returned at that same boundary");
    assertEquals(
        0L,
        ledger.rewardBalanceOf(CRED_D),
        "an unregistered return account is not credited");
    assertEquals(
        TREASURY + DEPOSIT_D,
        ledger.pots().orElseThrow().treasury(),
        "D's deposit goes to the treasury, the existing unclaimed rule");
    for (Governance.GovActionId id :
        List.of(crossed.actions().a, crossed.actions().b, crossed.actions().c, crossed.actions().d)) {
      assertFalse(
          ledger.proposalDeposits().containsKey(id),
          "the tracked entry is consumed, so a later expiry scan cannot pay " + id + " again");
    }

    long rewardB = ledger.rewardBalanceOf(CRED_B);
    long rewardC = ledger.rewardBalanceOf(CRED_C);
    long treasury = ledger.pots().orElseThrow().treasury();
    assertEquals(DEPOSIT_B, rewardB, "the second boundary did not pay B again");
    assertEquals(DEPOSIT_C, rewardC, "the second boundary did not pay C again");
    assertEquals(TREASURY + DEPOSIT_D, treasury, "the second boundary did not pay D again");

    while (ledger.currentEpoch() < EXPIRES_AFTER + 2) {
      ledger.tickEpoch();
    }
    assertEquals(
        DEPOSIT_A, ledger.rewardBalanceOf(CRED_A), "expiry does not pay A's deposit a second time");
    assertEquals(
        DEPOSIT_B, ledger.rewardBalanceOf(CRED_B), "expiry does not pay B's deposit a second time");
    assertEquals(
        DEPOSIT_C, ledger.rewardBalanceOf(CRED_C), "expiry does not pay C's deposit a second time");
    assertEquals(0L, ledger.rewardBalanceOf(CRED_D), "expiry does not credit D's absent account");
    assertEquals(
        TREASURY + DEPOSIT_D,
        ledger.pots().orElseThrow().treasury(),
        "expiry does not move D's deposit into the treasury a second time");
  }

  @Test
  void w35ReturnsRemovedDepositsAfterTheFreeze() {
    Case crossed = cross(LeiosPrototype.NONE);

    assertEquals(
        1L, // an empty mark's total is defaulted to 1 (State/Stake.hs:157-159), not 0
        crossed.markAtRemoval(),
        "Conway order: SNAP at Epoch.hs:289 runs before the return, so this boundary's mark"
            + " excludes the deposits");
    assertReturnedOnce(crossed);
    assertEquals(
        RETURNED_STAKE,
        crossed.markAtNext(),
        "the next boundary's mark is the first one that includes the returned stake, once");
  }

  @Test
  void w36ReturnsRemovedDepositsBeforeTheFreeze() {
    Case crossed = cross(LeiosPrototype.W36);

    assertEquals(
        RETURNED_STAKE,
        crossed.markAtRemoval(),
        "Dijkstra order: the return at Epoch.hs:191-193 is inside the mark frozen at :231");
    assertReturnedOnce(crossed);
    assertEquals(
        RETURNED_STAKE,
        crossed.markAtNext(),
        "the next boundary freezes the same stake and does not add the deposits again");
  }

  /**
   * {@code buildGovernance} consults the UTxO view only for presence. Any real call is a bug in
   * the wiring.
   */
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
