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

import static org.junit.jupiter.api.Assertions.assertNull;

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
 * WS52 H1 — owner decision 2026-09-29: a from-genesis boot ({@code basePoint == null}) arms NO
 * recurring RATIFY monitor.
 *
 * <p>WS42 (WS38 M2) armed it from genesis, but a warm restart of a from-genesis node rebuilds σ with
 * the σ-only replay, which has no RATIFY inputs and starts governance empty; a monitor running on
 * that partial state makes σ depend on the node's restart history (σ drives leadership, header
 * checks and Leios vote seats on magic-164). Until the σ-only rebuild replays the RATIFY decisions
 * and governance inputs (a cold-vs-warm equality test), the from-genesis arm stays off, as before
 * WS42. This pins that: the production-shaped from-genesis wiring yields no seed and no monitor.
 */
final class Regression_ws52_no_genesis_ratify_monitor {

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

  /** (−) A production-shaped from-genesis boot has no RATIFY seed and therefore no monitor. */
  @Test
  void aNullBasePointBootArmsNoRatifyMonitor() {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 0L);
    LedgerStateTracker tracker =
        new LedgerStateTracker(ledger, EpochSchedule.forNetwork("preview"));

    var wiring = fromGenesisGovernanceWithNoBasePoint(tracker);
    assertNull(
        wiring.ratifySeed(),
        "WS52 H1: a from-genesis boot (null basePoint) must not arm the recurring RATIFY monitor"
            + " until the σ-only warm rebuild replays the RATIFY decisions");
    assertNull(
        FullNodeMain.buildRatifyMonitor(
            wiring.ratifySeed(), wiring.governanceTracker(), tracker, null, null, null),
        "no seed ⇒ no monitor");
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
