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
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * B1 through the real RATIFY monitor, with the LedgerStage composition helpers ({@link
 * LedgerStage#withShadow}, {@link LedgerStage#withShadowRollback}, {@link LedgerStage#shadowTap})
 * on the live genesis files: a ParameterChange in the live epoch-24 shape (keys 45 and 46 to 308000
 * and 2000000) ratified in epoch 0 and enacted into epoch 2, folded as the boot re-fold folds a
 * stored chain, then rolled back across.
 *
 * <p>Limit: this drives the monitor and the helpers {@code LedgerStage.build} calls, not {@code
 * build} itself (a full boot over a stored chain with such a proposal does not exist as a fixture).
 * The stored-chain re-fold through {@code rebuildFromGenesis} is {@code
 * Regression_b1_refold_of_a_stored_chain}.
 */
final class Regression_b1_epoch24_shape_through_the_real_monitor {

  @TempDir Path dir;

  private final List<String> lines = new ArrayList<>();

  @AfterEach
  void clean() {
    GenesisParamShadow.resetForTesting();
  }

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

  /** {@code 20: [ ParameterChange({45: 308000, 46: 2000000}) ]}: the live epoch-24 shape. */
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
        .writeUInt(45) // maxEndorserBlockReferencesSize
        .writeUInt(308_000)
        .writeUInt(46) // maxEndorserBlockTxsSize
        .writeUInt(2_000_000)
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

  private static String text(String name) throws Exception {
    try (InputStream in =
        Regression_b1_epoch24_shape_through_the_real_monitor.class.getResourceAsStream(
            "/genesis/live-d68984be/" + name)) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static boolean has(String metrics, String line) {
    return metrics.lines().anyMatch(l -> l.equals(line));
  }

  @Test
  void theEnactmentIsFollowedTheRefoldIsSummarisedOnceAndARollbackUndoesIt() throws Exception {
    for (String f : List.of("shelley", "alonzo", "conway", "dijkstra")) {
      Files.writeString(dir.resolve(f + "-genesis.json"), text(f + "-genesis.json"));
    }
    ShelleyGenesis shelley = ShelleyGenesis.parse(text("shelley-genesis.json"));
    DijkstraGenesis dijkstra = DijkstraGenesis.parse(text("dijkstra-genesis.json"));
    long sizeRb = shelley.pparamScalars().get("maxBlockBodySize");
    LeiosParamsSchedule leios =
        LeiosBootWiring.leiosScheduleFor(
            LeiosPrototype.W42, Optional.of(dijkstra), shelley.slotLengthMillis(), sizeRb);
    RefScriptCapSchedule caps = RefScriptCapSchedule.of(dijkstra);
    ProtocolParams mempoolBase = caps.applyGenesis(shelley.protocolParams());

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
            Optional.of(
                ShelleyGenesis.parse(text("shelley-genesis.json").replace("21600", "86400"))));
    GenesisParamShadow shadow =
        GenesisParamShadow.create(
            dir.resolve("shelley-genesis.json"),
            shelley,
            new GenesisParamShadow.Sources(
                wiring.ratifySeed().currentPParams(),
                mempoolBase,
                caps,
                leios,
                () -> 12,
                ConwayProtocolParams.pparams(),
                LeiosPrototype.W42,
                shelley.slotLengthMillis(),
                sizeRb));
    assertNotNull(shadow);
    assertTrue(shadow.built());
    shadow.tapForTesting(lines::add);

    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(
            wiring.ratifySeed(), wiring.governanceTracker(), tracker, null, null, null);
    assertNotNull(monitor);
    monitor.setEnactedParameterUpdatesSink(
        LedgerStage.withShadow(
            (epoch, updates) -> {
              leios.enact(epoch, updates);
              caps.enact(epoch, updates);
            },
            shadow));
    monitor.setRolledBackToEpochSink(
        LedgerStage.withShadowRollback(
            epoch -> {
              leios.discardAfter(epoch);
              caps.discardAfter(epoch);
            },
            shadow));
    LedgerStage.shadowTap(shadow).accept(monitor);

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
    shadow.endRefold();

    // The enactment: both schedules and B1 hold 308000 / 2000000 from epoch 2, not before.
    assertEquals(308_000, leios.paramsFor(2).sizeEb());
    assertEquals(40_000, leios.paramsFor(1).sizeEb());
    assertEquals("308000", entry(shadow, 2, 42));
    assertEquals("40000", entry(shadow, 1, 42));
    String m = shadow.prometheus();
    assertTrue(has(m, "bean_genesis_params_stale_keys_total 0"), m);
    assertTrue(has(m, "bean_genesis_params_compared{consumer=\"leios\"} 1"), m);
    assertTrue(has(m, "bean_genesis_params_disagreeing_keys{consumer=\"leios\"} 0"), m);
    assertTrue(has(m, "bean_genesis_params_disagreeing_keys{consumer=\"ref_script_caps\"} 0"), m);
    assertTrue(has(m, "bean_genesis_params_disagreeing_keys{consumer=\"mempool_major\"} 0"), m);
    // The version tap reported the boundaries it saw, keyed at the entering epoch.
    List<Long> epochs = shadow.state().changeEpochs();
    assertTrue(epochs.contains(2L), "the boundary into epoch 2 is keyed 2: " + epochs);

    // The re-fold: one summary line per standing (consumer, key), none for an agreeing consumer.
    List<String> summaries = lines.stream().filter(l -> l.contains("re-fold:")).toList();
    assertFalse(summaries.isEmpty(), lines.toString());
    assertEquals(summaries.size(), summaries.stream().distinct().count(), "one line each");
    assertTrue(
        summaries.stream().anyMatch(l -> l.contains("ratify key 8 (nOpt)")), summaries.toString());
    assertFalse(
        summaries.stream().anyMatch(l -> l.contains("re-fold: leios ")), summaries.toString());

    // A rollback to epoch 1 undoes the boundary in the schedules and in B1 alike.
    monitor.rollbackTo(new LedgerPoint(EPOCH_LENGTH + 6, block2.headerHash()));
    assertEquals(40_000, leios.paramsFor(2).sizeEb());
    assertEquals("40000", entry(shadow, 2, 42));
    assertFalse(shadow.state().changeEpochs().contains(2L));
  }

  /** B1's served entry {@code index} at {@code epoch}, as a number. */
  private static String entry(GenesisParamShadow shadow, long epoch, int index) {
    return Long.toString(
        ParamCbor.uint(GenesisPParams.slots(shadow.state().servedArrayFor(epoch)).get(index)));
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
