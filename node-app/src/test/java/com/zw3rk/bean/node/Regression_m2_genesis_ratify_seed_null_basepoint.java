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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * WS38 M2 — a <b>production-shaped</b> from-genesis boot (a genuinely {@code null} {@code
 * basePoint}, exactly what {@code SnapshotBundleLoader} always hands a snapshot-less boot — see
 * {@code SnapshotBundleLoader.java:122-141}) must still arm a {@code RatifyMonitor}, and that
 * monitor's live wiring must carry the DRep-delegation major across the PV10 boundary.
 *
 * <p><b>The defect.</b> {@code GovernanceBoot.buildRatifySeed}'s from-genesis arm returned {@code
 * null} whenever {@code basePoint == null} (the "no point to date the boot from" guard), which is
 * <em>every</em> real from-genesis boot: {@code SnapshotBundleLoader.load} only ever assigns {@code
 * basePoint} inside its snapshot-present branch. So on a real snapshot-less boot (magic-164) {@code
 * buildRatifyMonitor} always saw a {@code null} seed and never armed — no recurring RATIFY, no
 * enacted-deposit return, no {@code adoptDelegatedProtocolMajor} carrying the DRep-delegation major
 * across a from-genesis hard fork.
 *
 * <p><b>Why the existing K-ENACTSEED regression did not catch it.</b> {@code
 * Regression_kenactseed_from_genesis_returns_enacted_deposit} models "from genesis" correctly for
 * {@code snapshotStateBytes}/{@code snapshotQueryState} (both {@code null}), but its {@code
 * fromGenesisGovernance} helper hands {@code buildGovernance} a synthetic {@code new
 * LedgerPoint(0L, filled(32, 0))} for {@code basePoint} — byte-identical to {@code
 * FullNodeMain.GENESIS_POINT} — which walks straight past the null-basePoint guard this defect
 * lives in. Three other regressions in this package do the same. This test instead passes the value
 * a real from-genesis boot actually produces: {@code null}.
 *
 * <p><b>The fix</b> (cardano-ledger {@code a8202cd7f3}, Conway {@code Translation.hs:71-83}):
 * upstream installs governance state — the committee, both voting-threshold groups, an empty
 * completed pulser — at the CONWAY TRANSLATION, from the Conway genesis fields, with no other "boot
 * instant" to date it from. A from-genesis fold has no earlier point than the chain's origin
 * either, so {@code buildRatifySeed} now dates itself from {@code FullNodeMain.GENESIS_POINT} (slot
 * 0) exactly when {@code basePoint} is {@code null} — the same coalescing idiom {@code
 * FollowStage.java:161} already applies to the fold's own start point.
 */
final class Regression_m2_genesis_ratify_seed_null_basepoint {

  private static final long EPOCH_LENGTH = 86_400L; // preview's linear schedule
  private static final byte[] CC_COLD = filled(28, 0xC0);
  private static final byte[] CC_HOT = filled(28, 0xC1);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A one-member committee at quorum 1/1 and every OTHER threshold (incl. both {@code
   * hardForkInitiation} groups) at 0/1 — the committee gate is the only one this fixture leans on;
   * the DRep and SPO hard-fork gates auto-accept at ratio 0 against a 0 threshold (upstream's
   * {@code %?} safe division), exactly like every other zeroed group K-ENACTSEED already relies on.
   */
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
            "ppEconomicGroup": 0, "ppTechnicalGroup": 0, "ppGovGroup": 0,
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

  /**
   * A minimal shelley-genesis declaring protocol version 9.0 — {@code
   * VoteDelegationState.CONWAY_GENESIS_MAJOR} — so the from-genesis {@code genesisPParams} seed
   * (which {@code GovernanceBoot.buildGovernance} derives from {@code
   * shelleyGenesis.protocolMajor()}) starts in the Conway bootstrap phase this fixture migrates out
   * of. Every K-ENACTSEED-family fixture in this package passes {@code Optional.empty()} here
   * instead, which seeds major 0 — harmless for those tests (none reads the DRep-delegation major)
   * but wrong for this one, since the recurring monitor's sink re-applies the CURRENT candidate
   * major on every boundary, not only an enacting one.
   */
  private static ShelleyGenesis shelleyGenesis() {
    return ShelleyGenesis.parse(
        """
        {
          "networkMagic": 2,
          "networkId": "Testnet",
          "epochLength": 86400,
          "slotLength": 1,
          "activeSlotsCoeff": 0.05,
          "securityParam": 108,
          "slotsPerKESPeriod": 129600,
          "maxKESEvolutions": 62,
          "updateQuorum": 3,
          "maxLovelaceSupply": 45000000000000000,
          "systemStart": "2026-01-01T00:00:00Z",
          "genDelegs": {},
          "protocolParams": {
            "minFeeA": 44,
            "minFeeB": 155381,
            "maxBlockBodySize": 90112,
            "maxTxSize": 16384,
            "maxBlockHeaderSize": 1100,
            "keyDeposit": 2000000,
            "poolDeposit": 500000000,
            "minPoolCost": 0,
            "decentralisationParam": 0,
            "rho": 0.003,
            "tau": 0.2,
            "a0": 0.3,
            "nOpt": 150,
            "protocolVersion": { "major": 9, "minor": 0 }
          }
        }
        """);
  }

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  /** {@code transaction_body { 4: [ auth_committee_hot ] }} — the committee's on-chain hot key. */
  private static byte[] certsBody() {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(1);
    w.writeArrayHeader(3).writeUInt(14); // auth_committee_hot
    credential(w, CC_COLD);
    credential(w, CC_HOT);
    return w.toByteArray();
  }

  /**
   * {@code transaction_body { 20: [ HardForkInitiation(major=10, minor=0) ] }} — the DRep-major
   * migration this fixture drives.
   */
  private static byte[] hardForkProposalBody() {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4) // proposal_procedure = [deposit, reward_account, gov_action, anchor]
        .writeUInt(0L)
        .writeBytes(rewardAccount())
        .writeArrayHeader(3) // gov_action [1, prev/nil, protocol_version]
        .writeUInt(1)
        .writeNull()
        .writeArrayHeader(2)
        .writeUInt(10) // target major — crosses VoteDelegationState.POST_BOOTSTRAP_MAJOR
        .writeUInt(0)
        .writeArrayHeader(2) // anchor
        .writeBytes(filled(8, 1))
        .writeBytes(filled(32, 2));
    return w.toByteArray();
  }

  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(filled(28, 0x11), 0, a, 1, 28);
    return a;
  }

  /** {@code transaction_body { 19: { cc_hot: Yes } }} on the tabled hard-fork action. */
  private static byte[] votesBody(Governance.GovActionId action) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(19).writeMapHeader(1);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(CC_HOT); // voter = [0, cc_hot_keyhash]
    w.writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(action.txId())
        .writeUInt(action.index())
        .writeArrayHeader(2)
        .writeUInt(1) // Yes
        .writeNull();
    return w.toByteArray();
  }

  /** The EB wire form the governance fold accepts: {@code [body, wits, is_valid, aux]}. */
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
   * The from-genesis boot's own governance wiring — the production method, with the arguments
   * {@code run()} passes on a snapshot-less boot, and the <b>real</b> {@code basePoint} such a boot
   * gets: {@code null}. This is the one line that differs from every from-genesis fixture already
   * in this package.
   */
  private static FullNodeMain.GovernanceWiring fromGenesisGovernanceWithNoBasePoint(
      LedgerStateTracker tracker) {
    return FullNodeMain.buildGovernance(
        null, // snapshotStateBytes — from genesis
        null, // snapshotQueryState — from genesis
        "preview",
        null, // basePoint — what SnapshotBundleLoader actually hands a snapshot-less boot
        false,
        new NoUtxo(),
        Optional.empty(),
        null, // blockValidator — a snapshot-less boot has none
        null, // mempool
        () ->
            tracker
                .ledgerState()
                .pots()
                .map(com.zw3rk.bean.ledger.conway.Pots::treasury)
                .orElse(0L),
        Optional.of(conwayGenesis()),
        Optional.of(shelleyGenesis()));
  }

  /**
   * (+) A production-shaped from-genesis boot — {@code basePoint == null} — still arms a monitor,
   * and the DRep-delegation major migrates when the boot's own ratification chain enacts a hard
   * fork into major 10.
   *
   * <p>Before the fix this failed at the first assertion: {@code buildRatifySeed} returned {@code
   * null} for a null {@code basePoint}, so {@code buildRatifyMonitor} returned {@code null} too.
   */
  @Test
  void aNullBasePointBootStillArmsTheMonitorAndMigratesTheDrepMajorAtPv10() {
    byte[] proposal = hardForkProposalBody();
    Governance.GovActionId action = new Governance.GovActionId(ConwayTx.txId(proposal), 0);

    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 0L);
    LedgerStateTracker tracker =
        new LedgerStateTracker(ledger, EpochSchedule.forNetwork("preview"));

    var wiring = fromGenesisGovernanceWithNoBasePoint(tracker);
    assertNotNull(
        wiring.ratifySeed(),
        "a null basePoint must not blank the from-genesis RatifySeed — Conway installs"
            + " governance at the translation, not at a snapshot boot instant");
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(
            wiring.ratifySeed(), wiring.governanceTracker(), tracker, null, null, null);
    assertNotNull(
        monitor,
        "a production-shaped from-genesis boot (null basePoint) must arm a RatifyMonitor —"
            + " WS38 M2: it never did, so no from-genesis producer ever returned an enacted"
            + " deposit or migrated the DRep-delegation major");

    assertEquals(
        com.zw3rk.bean.ledger.conway.VoteDelegationState.CONWAY_GENESIS_MAJOR,
        wiring.governanceTracker().delegationState().enactedMajor(),
        "starts at the Conway genesis major (9) — nothing has enacted yet");

    // Block 1 (epoch 0): the committee authorizes its hot key, tables the hard fork, and votes.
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

    // Block 2 crosses into epoch 1: Conway entry's empty era pulser (Translation.hs:71-83)
    // consumes this boundary, so nothing enacts yet.
    var block2 =
        SyntheticLeiosBlocks.v2Block(
            2, EPOCH_LENGTH + 5, block1.headerHash(), null, false, null, List.of());
    LedgerPoint at2 = new LedgerPoint(EPOCH_LENGTH + 5, block2.headerHash());
    tracker.applyBlock(at2, block2.block());
    monitor.applyBlock(at2, block2.block());
    assertEquals(
        com.zw3rk.bean.ledger.conway.VoteDelegationState.CONWAY_GENESIS_MAJOR,
        wiring.governanceTracker().delegationState().enactedMajor(),
        "the era-entry pulser is empty — the boundary into epoch 1 enacts nothing");

    // Block 3 crosses into epoch 2: the epoch-0 hard fork enacts, bumping the served major to 10.
    var block3 =
        SyntheticLeiosBlocks.v2Block(
            3, 2 * EPOCH_LENGTH + 5, block2.headerHash(), null, false, null, List.of());
    LedgerPoint at3 = new LedgerPoint(2 * EPOCH_LENGTH + 5, block3.headerHash());
    tracker.applyBlock(at3, block3.block());
    assertEquals(
        List.of(action),
        monitor.enactedIdsForEpoch(2L),
        "the hard fork is the only tabled action, so it alone is the epoch-2 enactment");
    monitor.applyBlock(at3, block3.block());

    assertEquals(
        com.zw3rk.bean.ledger.conway.VoteDelegationState.POST_BOOTSTRAP_MAJOR,
        wiring.governanceTracker().delegationState().enactedMajor(),
        "adoptDelegatedProtocolMajor must carry the enacted major into the DRep-delegation"
            + " index at the PV10 boundary — WS29's from-genesis migration, dead while this"
            + " monitor never armed");
  }

  /**
   * {@code buildGovernance} consults {@code snapshotUtxo} only for presence. Any real call is a bug
   * in the wiring under test.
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
