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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * PARAM-RESTORE (phase 1), the restart case: a from-genesis node refolds its stored chain through a
 * fresh RATIFY monitor on every boot, and that refold alone rebuilds the governed Leios schedule
 * ({@code LedgerStage} wires the sink before the replay). This pins that a second life over the
 * same chain ends on the same schedule table as the life that never restarted, using the
 * K-ENACTSEED / L-GOVPARAM fixture (a committee-size and tau change ratified at epoch 0 and
 * enacted into epoch 2).
 * The negative case shows what the table looks like without the refold.
 */
final class Regression_paramrestore_refold_rebuilds_the_schedule {

  private static final long EPOCH_LENGTH = 86_400L;
  private static final long DEPOSIT = 100_000_000_000L;

  private static final byte[] CC_COLD = filled(28, 0xC0);
  private static final byte[] CC_HOT = filled(28, 0xC1);
  private static final byte[] DREP = filled(28, 0xD0);
  private static final byte[] DREP_DELEGATOR = filled(28, 0xD1);
  private static final byte[] RETURN_STAKE = filled(28, 0x11);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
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

  /** magic-164's dijkstra-genesis Leios block (runbook §"Endorser-block limits"). */
  private static final LeiosGenesisParams DIJKSTRA =
      new LeiosGenesisParams(
          1_000,
          4_000,
          40_000,
          900,
          new Ratio(BigInteger.valueOf(3), BigInteger.valueOf(4)),
          100_000,
          1_000_000,
          1,
          1,
          4_000_000);

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  private static byte[] certsBody() {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(3);
    w.writeArrayHeader(3).writeUInt(14); // auth_committee_hot
    credential(w, CC_COLD);
    credential(w, CC_HOT);
    w.writeArrayHeader(4).writeUInt(16); // reg_drep_cert
    credential(w, DREP);
    w.writeUInt(2_000_000L).writeNull();
    w.writeArrayHeader(3).writeUInt(9); // vote_deleg_cert
    credential(w, DREP_DELEGATOR);
    credential(w, DREP);
    return w.toByteArray();
  }

  /** {@code 20: [ ParameterChange({43: 500, 44: #6.30([4, 5])}) ]}. */
  private static byte[] proposalBody() {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4)
        .writeUInt(DEPOSIT)
        .writeBytes(rewardAccount())
        .writeArrayHeader(4)
        .writeUInt(0) // parameter_change_action
        .writeNull()
        .writeMapHeader(2)
        .writeUInt(43) // leiosCommitteeSize
        .writeUInt(500)
        .writeUInt(44) // leiosQuorumStakeThreshold
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(4)
        .writeUInt(5)
        .writeNull() // policy_hash
        .writeArrayHeader(2)
        .writeText("u")
        .writeBytes(filled(32, 2));
    return w.toByteArray();
  }

  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(RETURN_STAKE, 0, a, 1, 28);
    return a;
  }

  private static byte[] votesBody(Governance.GovActionId action) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(19).writeMapHeader(2);
    for (Object[] v : new Object[][] {{0, CC_HOT}, {2, DREP}}) {
      w.writeArrayHeader(2).writeUInt((Integer) v[0]).writeBytes((byte[]) v[1]);
      w.writeMapHeader(1)
          .writeArrayHeader(2)
          .writeBytes(action.txId())
          .writeUInt(action.index())
          .writeArrayHeader(2)
          .writeUInt(1) // Yes
          .writeNull();
    }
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

  /**
   * One process lifetime: a fresh ledger, governance and RATIFY monitor feeding {@code schedule},
   * folding the same three-block chain. A restart of a from-genesis node is exactly this again over
   * the stored chain (the refold), with a new schedule.
   */
  private static void fold(LeiosParamsSchedule schedule) {
    byte[] proposal = proposalBody();
    Governance.GovActionId action = new Governance.GovActionId(ConwayTx.txId(proposal), 0);
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 0L);
    ledger.seedDelegations(new HashMap<>());
    LedgerStateTracker tracker =
        new LedgerStateTracker(ledger, EpochSchedule.forNetwork("preview"));
    FullNodeMain.GovernanceWiring wiring =
        FullNodeMain.buildGovernance(
            null,
            null,
            "preview",
            new LedgerPoint(0L, filled(32, 0)),
            false,
            new NoUtxo(),
            Optional.empty(),
            null,
            null,
            () -> 0L,
            Optional.of(conwayGenesis()),
            Optional.empty());
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(
            wiring.ratifySeed(), wiring.governanceTracker(), tracker, null, null, null);
    assertNotNull(monitor, "the from-genesis boot arms a RatifyMonitor");
    monitor.setEnactedParameterUpdatesSink(schedule::enact);

    var block1 = SyntheticLeiosBlocks.v2Block(1, 10L, filled(32, 1), null, false, null, List.of());
    wiring
        .governanceTracker()
        .applyBlock(
            new LedgerPoint(10L, block1.headerHash()),
            block1.block(),
            List.of(
                standaloneTx(certsBody()),
                standaloneTx(proposal),
                standaloneTx(votesBody(action))));
    var block2 =
        SyntheticLeiosBlocks.v2Block(
            2, EPOCH_LENGTH + 5, block1.headerHash(), null, false, null, List.of());
    tracker.applyBlock(new LedgerPoint(EPOCH_LENGTH + 5, block2.headerHash()), block2.block());
    var block3 =
        SyntheticLeiosBlocks.v2Block(
            3, 2 * EPOCH_LENGTH + 5, block2.headerHash(), null, false, null, List.of());
    tracker.applyBlock(new LedgerPoint(2 * EPOCH_LENGTH + 5, block3.headerHash()), block3.block());
    assertEquals(2L, ledger.currentEpoch(), "the fixture crossed into epoch 2");
  }

  @Test
  void aRestartThatRefoldsTheChainEndsOnTheSameTableAsTheRunThatNeverRestarted() {
    LeiosParamsSchedule neverRestarted = new LeiosParamsSchedule(DIJKSTRA, 1_000, 90_112);
    fold(neverRestarted);
    LeiosParamsSchedule restarted = new LeiosParamsSchedule(DIJKSTRA, 1_000, 90_112);
    fold(restarted); // the refold of the stored chain, into a schedule that starts at genesis

    assertEquals(500, neverRestarted.paramsFor(2).committeeSize(), "the enactment is in force");
    assertEquals(neverRestarted.describe(), restarted.describe(), "tables equal across restart");
    assertEquals(neverRestarted.changeEpochs(), restarted.changeEpochs());
    assertEquals(List.of(2L), restarted.changeEpochs());
    assertEquals(500, restarted.paramsFor(2).committeeSize());
    assertEquals(900, restarted.paramsFor(1).committeeSize(), "epoch 1 keeps the genesis size");
  }

  @Test
  void aRestartThatDoesNotRefoldWouldLoseTheEnactmentAndTheTableSaysSo() {
    LeiosParamsSchedule neverRestarted = new LeiosParamsSchedule(DIJKSTRA, 1_000, 90_112);
    fold(neverRestarted);
    LeiosParamsSchedule notRefolded = new LeiosParamsSchedule(DIJKSTRA, 1_000, 90_112);

    assertNotEquals(neverRestarted.describe(), notRefolded.describe());
    assertEquals(900, notRefolded.paramsFor(2).committeeSize(), "genesis value: the gap");
    assertEquals(List.of(), notRefolded.changeEpochs());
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
