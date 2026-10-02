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
 * WS45: when a proposal expires, the proposals that chain off it are removed with it, and their
 * deposits return at that same boundary, not at the end of their own lifetimes.
 *
 * <p>Upstream ({@code a8202cd7f3}): {@code proposalsApplyEnactment} starts with {@code
 * proposalsRemoveWithDescendants expiredGais} ({@code Conway/Governance/Proposals.hs:503-504},
 * {@code :465-481}), so the "expired" map it returns holds the expired actions and every
 * descendant. The EPOCH rule returns the deposits of {@code expired ∪ enacted ∪
 * removedDueToEnactment} ({@code Conway/Rules/Epoch.hs:318-333}).
 *
 * <p>The real case is preprod. ParameterChange {@code 78a9aafe…#0} was tabled in epoch 305 and
 * expired entering 313. ParameterChanges {@code 9b3fc0fa…#0} and {@code 4f2b214e…#0} (tabled in
 * epoch 311, each with a 1,000 ADA deposit) chain off it. Koios {@code proposal_list} shows all
 * three dropped in epoch 313, and {@code totals.deposits_proposal} drops from 7e9 to 6e9 while two
 * new InfoActions arrive. A bean σ tracker with no RATIFY monitor (the monitored soak) held both
 * children until their own expiry, 2e9 above Koios entering 313, 314 and 315.
 *
 * <p>The fixture is that topology on the from-genesis boot wiring ({@code buildGovernance} → {@code
 * buildRatifyMonitor}). P is tabled in epoch 0 with lifetime 1, so it expires after epoch 1 and is
 * removed entering epoch 3. C1 and C2 chain off P, are tabled in epoch 1, and expire after epoch 2
 * on their own, which would remove them entering epoch 4.
 */
final class Regression_expired_parent_descendant_deposit {

  private static final long EPOCH_LENGTH = 86_400L;
  private static final long TREASURY = 1_000L;
  private static final long DEPOSIT_P = 1_000L;
  private static final long DEPOSIT_C1 = 2_000L;
  private static final long DEPOSIT_C2 = 3_000L;
  private static final long LIFETIME = 1L;
  private static final long P_EXPIRES_AFTER = 0L + LIFETIME;
  private static final long C_EXPIRES_AFTER = 1L + LIFETIME;

  private static final byte[] STAKE_P = filled(28, 0x11);
  private static final byte[] STAKE_C1 = filled(28, 0x22);
  private static final byte[] STAKE_C2 = filled(28, 0x33);
  private static final byte[] POOL = filled(28, 0x99);
  private static final Credential CRED_P = Credential.keyHash(STAKE_P);
  private static final Credential CRED_C1 = Credential.keyHash(STAKE_C1);
  private static final Credential CRED_C2 = Credential.keyHash(STAKE_C2);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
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
          "govActionLifetime": %d,
          "govActionDeposit": 100000000000,
          "dRepDeposit": 2000000,
          "dRepActivity": 100,
          "committee": {
            "members": { "keyHash-%s": 1000 },
            "threshold": { "numerator": 1, "denominator": 1 }
          }
        }
        """
            .formatted(LIFETIME, java.util.HexFormat.of().formatHex(filled(28, 0xC0))));
  }

  /**
   * A {@code ParameterChange} of {@code minFeeA} (key 0), like the preprod children. {@code
   * prevTxId == null} is the root parent; otherwise the action chains off {@code [prevTxId, 0]}.
   */
  private static byte[] parameterChange(
      long deposit, byte[] returnStake, long minFeeA, byte[] prevTxId) {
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
        .writeUInt(0)
        .writeUInt(minFeeA)
        .writeNull()
        .writeArrayHeader(2)
        .writeBytes(filled(8, 1))
        .writeBytes(filled(32, 2));
    return w.toByteArray();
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
    final byte[] bodyP;
    final byte[] bodyC1;
    final byte[] bodyC2;
    final Governance.GovActionId p;
    final Governance.GovActionId c1;
    final Governance.GovActionId c2;

    Actions() {
      bodyP = parameterChange(DEPOSIT_P, STAKE_P, 44, null);
      p = new Governance.GovActionId(ConwayTx.txId(bodyP), 0);
      bodyC1 = parameterChange(DEPOSIT_C1, STAKE_C1, 30, p.txId());
      bodyC2 = parameterChange(DEPOSIT_C2, STAKE_C2, 31, p.txId());
      c1 = new Governance.GovActionId(ConwayTx.txId(bodyC1), 0);
      c2 = new Governance.GovActionId(ConwayTx.txId(bodyC2), 0);
    }
  }

  private static LedgerState ledger(LeiosPrototype prototype, Actions actions) {
    LedgerState ls = new LedgerState();
    ls.setLeiosPrototype(prototype);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedPots(new Pots(TREASURY, 0L, 0L));
    ls.seedDelegations(new HashMap<>(Map.of(CRED_P, POOL, CRED_C1, POOL, CRED_C2, POOL)));
    ls.seedProposalDeposits(
        Map.of(
            actions.p, tracked(DEPOSIT_P, STAKE_P),
            actions.c1, tracked(DEPOSIT_C1, STAKE_C1),
            actions.c2, tracked(DEPOSIT_C2, STAKE_C2)),
        Map.of(
            actions.p, P_EXPIRES_AFTER,
            actions.c1, C_EXPIRES_AFTER,
            actions.c2, C_EXPIRES_AFTER));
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

  /** P in epoch 0, C1 and C2 in epoch 1, then the boundaries into epochs 1, 2 and 3. */
  private static LedgerState crossIntoParentRemoval(LeiosPrototype prototype) {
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
            List.of(standaloneTx(actions.bodyP)));

    var block2 =
        SyntheticLeiosBlocks.v2Block(
            2, EPOCH_LENGTH + 5, block1.headerHash(), null, false, null, List.of());
    LedgerPoint at2 = new LedgerPoint(EPOCH_LENGTH + 5, block2.headerHash());
    monitor.captureGovernanceBeforeCrossingBlock(1L);
    wiring.governanceTracker().applyBlock(at2, block2.block());
    tracker.applyBlock(at2, block2.block());
    monitor.applyBlock(at2, block2.block());

    var block2b =
        SyntheticLeiosBlocks.v2Block(
            3, EPOCH_LENGTH + 100, block2.headerHash(), null, false, null, List.of());
    LedgerPoint at2b = new LedgerPoint(EPOCH_LENGTH + 100, block2b.headerHash());
    wiring
        .governanceTracker()
        .applyBlock(
            at2b,
            block2b.block(),
            List.of(standaloneTx(actions.bodyC1), standaloneTx(actions.bodyC2)));
    tracker.applyBlock(at2b, block2b.block());
    monitor.applyBlock(at2b, block2b.block());

    GovState gov = wiring.governanceTracker().govState();
    assertEquals(
        Optional.of(actions.p),
        gov.proposal(actions.c1).orElseThrow().action().prevActionId(),
        "precondition: C1 chains off P");
    assertEquals(
        Optional.of(actions.p),
        gov.proposal(actions.c2).orElseThrow().action().prevActionId(),
        "precondition: C2 chains off P");
    assertEquals(
        Set.of(actions.p, actions.c1, actions.c2),
        gov.idsRemovedByEnactment(List.of(), List.of(actions.p)),
        "precondition: P expiring removes P and both children (Proposals.hs:465-481,503-504)");

    var block3 =
        SyntheticLeiosBlocks.v2Block(
            4, 2 * EPOCH_LENGTH + 5, block2b.headerHash(), null, false, null, List.of());
    LedgerPoint at3 = new LedgerPoint(2 * EPOCH_LENGTH + 5, block3.headerHash());
    monitor.captureGovernanceBeforeCrossingBlock(2L);
    tracker.applyBlock(at3, block3.block());
    monitor.applyBlock(at3, block3.block());
    assertEquals(
        Set.of(actions.p, actions.c1, actions.c2),
        ledger.proposalDeposits().keySet(),
        "precondition: nothing expired entering epoch 2 (P expires after epoch 1)");

    var block4 =
        SyntheticLeiosBlocks.v2Block(
            5, 3 * EPOCH_LENGTH + 5, block3.headerHash(), null, false, null, List.of());
    LedgerPoint at4 = new LedgerPoint(3 * EPOCH_LENGTH + 5, block4.headerHash());
    monitor.captureGovernanceBeforeCrossingBlock(3L);
    tracker.applyBlock(at4, block4.block());
    monitor.applyBlock(at4, block4.block());
    assertTrue(
        wiring.governanceTracker().govState().tabledProposals().isEmpty(),
        "the live proposal set drops P and both children entering epoch 3");
    return ledger;
  }

  private static void assertChildrenReturnedWithParent(LedgerState ledger) {
    assertEquals(DEPOSIT_P, ledger.rewardBalanceOf(CRED_P), "P's deposit returns when P expires");
    assertEquals(
        DEPOSIT_C1,
        ledger.rewardBalanceOf(CRED_C1),
        "C1 is removed with its expired parent, so its deposit returns at that boundary");
    assertEquals(
        DEPOSIT_C2,
        ledger.rewardBalanceOf(CRED_C2),
        "C2 is removed with its expired parent, so its deposit returns at that boundary");
    assertTrue(
        ledger.proposalDeposits().isEmpty(),
        "no deposit stays tracked after the parent's removal boundary");
    assertEquals(TREASURY, ledger.pots().orElseThrow().treasury(), "nothing goes to the treasury");

    // Their own expiry boundary must not pay them a second time.
    ledger.tickEpoch();
    assertEquals(DEPOSIT_C1, ledger.rewardBalanceOf(CRED_C1), "C1 is not paid again");
    assertEquals(DEPOSIT_C2, ledger.rewardBalanceOf(CRED_C2), "C2 is not paid again");
  }

  @Test
  void w35ReturnsExpiredDescendantsWithTheParent() {
    assertChildrenReturnedWithParent(crossIntoParentRemoval(LeiosPrototype.W35));
  }

  @Test
  void w36ReturnsExpiredDescendantsWithTheParent() {
    assertChildrenReturnedWithParent(crossIntoParentRemoval(LeiosPrototype.W36));
  }

  /**
   * {@code buildGovernance} consults the UTxO view only for presence. Any real call is a bug in the
   * wiring.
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
