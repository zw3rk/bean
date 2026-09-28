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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ConwayGenesis;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression <b>K-ENACTSEED</b> — a from-genesis boot must return the deposit of an <b>enacted</b>
 * governance action at the enactment boundary.
 *
 * <p><b>The defect.</b> {@code FullNodeMain.buildRatifyMonitor} was guarded by {@code govSeed !=
 * null && … && snapshotQueryState != null}, and inside that guard sat the one line that installs
 * {@code LedgerStateTracker.setEnactedIdsForEpoch}. From genesis {@code govSeed} is
 * <em>always</em> null, so the tracker kept its default {@code e -> List.of()} and
 * {@code returnEnactedProposalDeposits} was handed an empty collection at every boundary, for ever.
 * Measured on magic-164: two enacted actions × 100 000 ADA never reached their return account,
 * deflating bean's total active stake ~0.055 % and — through the apparent-performance denominator —
 * under-paying <em>every</em> pool's reward by that fraction every epoch.
 *
 * <p><b>Why no existing test caught it.</b> {@code Regression_sigma8_enacted_gov_deposit_returns_to_sigma}
 * and {@code Regression_w36_tracker_enacted_ids_pre_tick} both pass, and both feed the enacted ids
 * to {@code LedgerState} / the tracker <em>directly</em>. Neither ever runs the boot wiring, which
 * is exactly where the gap was. This test therefore drives the real thing: {@code
 * buildGovernance(snapshotStateBytes = null, …)} → {@code buildRatifyMonitor}, over a live
 * {@code GovernanceTracker} and {@code LedgerStateTracker}.
 *
 * <p><b>What the fixture exercises.</b> A Conway genesis with a one-member constitutional committee
 * at quorum 1/1 and a DRep governance threshold of 1/1, so <em>both</em> gates are load-bearing:
 *
 * <ol>
 *   <li>the committee member authorizes a hot key on chain ({@code auth_committee_hot}, tag 14) —
 *       a from-genesis node has no snapshot {@code VState}, so this fold is the only source of it;
 *   <li>a DRep registers, a staker with 1 ADA of rewards delegates its vote to it;
 *   <li>a 1e11-deposit {@code ParameterChange} is tabled;
 *   <li>the committee hot key and the DRep both vote Yes;
 *   <li>the following two blocks cross into epoch 1 and then epoch 2. Conway entry's empty
 *       pulser (Translation.hs:71-83) enacts nothing at epoch 1; the epoch-0 votes enact at epoch 2.
 * </ol>
 *
 * <p>The (−) twin removes only the hot-key authorization: the same votes, the same boundaries, and
 * no enactment — so the assertion below cannot pass by accident on an unratified action.
 */
final class Regression_kenactseed_from_genesis_returns_enacted_deposit {

  private static final long EPOCH_LENGTH = 86_400L; // preview's linear schedule
  private static final long DEPOSIT = 100_000_000_000L; // the magic-164 govActionDeposit
  private static final long DREP_STAKE = 1_000_000L;

  private static final byte[] CC_COLD = filled(28, 0xC0);
  private static final byte[] CC_HOT = filled(28, 0xC1);
  private static final byte[] DREP = filled(28, 0xD0);
  private static final byte[] DREP_DELEGATOR = filled(28, 0xD1);
  private static final byte[] RETURN_STAKE = filled(28, 0x11);
  private static final Credential RETURN_CRED = Credential.keyHash(RETURN_STAKE);
  private static final byte[] POOL = filled(28, 0x99);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  // ---- the conway-genesis governance seed ------------------------------------------------------

  /**
   * A Conway genesis whose committee is one member at quorum 1/1 with a term far in the future, and
   * whose DRep governance-group threshold is 1/1. Every other threshold is 0/1, so exactly two
   * gates decide this fixture: the committee's and the DRep governance group's.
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

  // ---- transaction bodies ----------------------------------------------------------------------

  private static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  /**
   * {@code transaction_body { 4: [ auth_committee_hot, drep_registration, vote_delegation ] }} —
   * the certificates a fresh network's governance participants submit before they can vote.
   */
  private static byte[] certsBody(boolean authorizeCommitteeHot) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(4).writeArrayHeader(authorizeCommitteeHot ? 3 : 2);
    if (authorizeCommitteeHot) {
      w.writeArrayHeader(3).writeUInt(14); // auth_committee_hot
      credential(w, CC_COLD);
      credential(w, CC_HOT);
    }
    w.writeArrayHeader(4).writeUInt(16); // reg_drep_cert = (16, drep_credential, coin, anchor/nil)
    credential(w, DREP);
    w.writeUInt(2_000_000L).writeNull();
    w.writeArrayHeader(3).writeUInt(9); // vote_deleg_cert = (9, stake_credential, drep)
    credential(w, DREP_DELEGATOR);
    credential(w, DREP); // drep = [0, addr_keyhash]
    return w.toByteArray();
  }

  /**
   * {@code transaction_body { 20: [ ParameterChange(govActionLifetime) ] }} — a 1e11-deposit
   * proposal in the DRep GOVERNANCE group only, so no SPO gate applies (the pool thresholds only
   * bind a ParameterChange that touches the security group).
   */
  private static byte[] proposalBody() {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4) // proposal_procedure = [deposit, reward_account, gov_action, anchor]
        .writeUInt(DEPOSIT)
        .writeBytes(rewardAccount())
        .writeArrayHeader(4)
        .writeUInt(0) // parameter_change_action
        .writeNull() // prev gov_action_id — the root of the pparams chain
        .writeMapHeader(1)
        .writeUInt(29) // protocol_param_update: govActionLifetime (GOVERNANCE group)
        .writeUInt(50)
        .writeNull() // policy_hash
        .writeArrayHeader(2)
        .writeBytes(filled(8, 1))
        .writeBytes(filled(32, 2));
    return w.toByteArray();
  }

  /** {@code reward_account} for the proposal's return address: a mainnet-shaped stake key. */
  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(RETURN_STAKE, 0, a, 1, 28);
    return a;
  }

  /** {@code transaction_body { 19: { cc_hot: Yes, drep: Yes } }} on the tabled action. */
  private static byte[] votesBody(Governance.GovActionId action) {
    CborWriter w = new CborWriter().writeMapHeader(2).writeUInt(0).writeArrayHeader(0);
    w.writeUInt(19).writeMapHeader(2);
    voteFor(w, 0, CC_HOT, action); // voter = [0, cc_hot_keyhash]
    voteFor(w, 2, DREP, action); // voter = [2, drep_keyhash]
    return w.toByteArray();
  }

  private static void voteFor(CborWriter w, int role, byte[] hash, Governance.GovActionId action) {
    w.writeArrayHeader(2).writeUInt(role).writeBytes(hash);
    w.writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(action.txId())
        .writeUInt(action.index())
        .writeArrayHeader(2)
        .writeUInt(1) // Yes
        .writeNull(); // no anchor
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

  // ---- the from-genesis ledger the boot wiring is built over -----------------------------------

  /** Epoch 0, the 1e11 proposal tracked, the return account registered, the DRep voter funded. */
  private static LedgerState genesisLedger(Governance.GovActionId action) {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedDelegations(new HashMap<>(Map.of(RETURN_CRED, POOL)));
    ls.seedRewards(Map.of(Credential.keyHash(DREP_DELEGATOR), DREP_STAKE));
    ls.seedProposalDeposits(
        Map.of(
            action,
            new Governance.ProposalProcedure(
                DEPOSIT, rewardAccount(), new Governance.GovAction.InfoAction())),
        Map.of(action, 100L)); // far past this boundary — only the ENACT path can return it here
    return ls;
  }

  /**
   * The from-genesis boot's own governance wiring, then its RatifyMonitor — the two production
   * methods, with the arguments {@code run()} passes on a snapshot-less boot ({@code
   * snapshotStateBytes}, {@code snapshotQueryState}, {@code blockValidator} and {@code mempool} all
   * absent).
   */
  private static FullNodeMain.GovernanceWiring fromGenesisGovernance(LedgerStateTracker tracker) {
    return FullNodeMain.buildGovernance(
        null, // snapshotStateBytes — from genesis
        null, // snapshotQueryState — from genesis
        "preview",
        new LedgerPoint(0L, filled(32, 0)),
        false,
        new NoUtxo(),
        Optional.empty(),
        null, // blockValidator — a snapshot-less boot has none
        null, // mempool
        () -> tracker.ledgerState().pots().map(com.zw3rk.bean.ledger.conway.Pots::treasury)
            .orElse(0L),
        Optional.of(conwayGenesis()),
        Optional.empty());
  }

  /** Fold the fixture's governance, cross the boundary, and report what the return account holds. */
  private long runToBoundary(boolean authorizeCommitteeHot, List<String> log) {
    byte[] proposal = proposalBody();
    Governance.GovActionId action = new Governance.GovActionId(ConwayTx.txId(proposal), 0);

    LedgerState ledger = genesisLedger(action);
    LedgerStateTracker tracker =
        new LedgerStateTracker(ledger, EpochSchedule.forNetwork("preview"));
    var wiring = fromGenesisGovernance(tracker);
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(
            wiring.ratifySeed(), wiring.governanceTracker(), tracker, null, null, null);
    assertNotNull(monitor, "the from-genesis boot must arm a RatifyMonitor from the conway genesis");

    // Block 1 (epoch 0): the certificates, the proposal and the votes, carried as the anchored
    // closure — the same public 3-arg fold the follow loop drives.
    var block1 = SyntheticLeiosBlocks.v2Block(1, 10L, filled(32, 1), null, false, null, List.of());
    wiring
        .governanceTracker()
        .applyBlock(
            new LedgerPoint(10L, block1.headerHash()),
            block1.block(),
            List.of(
                standaloneTx(certsBody(authorizeCommitteeHot)),
                standaloneTx(proposal),
                standaloneTx(votesBody(action))));

    // Block 2 crosses into epoch 1. That boundary consumes the empty era-entry pulser, so it
    // enacts nothing. The monitor then freezes the epoch-0 proposals for the next boundary.
    var block2 =
        SyntheticLeiosBlocks.v2Block(
            2, EPOCH_LENGTH + 5, block1.headerHash(), null, false, null, List.of());
    LedgerPoint at2 = new LedgerPoint(EPOCH_LENGTH + 5, block2.headerHash());
    tracker.applyBlock(at2, block2.block());
    monitor.applyBlock(at2, block2.block());

    // Block 3 crosses into epoch 2: the enactment boundary. The tracker's sink runs first.
    var block3 =
        SyntheticLeiosBlocks.v2Block(
            3, 2 * EPOCH_LENGTH + 5, block2.headerHash(), null, false, null, List.of());
    LedgerPoint at3 = new LedgerPoint(2 * EPOCH_LENGTH + 5, block3.headerHash());
    tracker.applyBlock(at3, block3.block());
    log.addAll(
        monitor.enactedIdsForEpoch(2L).stream().map(Governance.GovActionId::toString).toList());

    java.io.ByteArrayOutputStream captured = new java.io.ByteArrayOutputStream();
    java.io.PrintStream original = System.out;
    try {
      System.setOut(new java.io.PrintStream(captured, true, java.nio.charset.StandardCharsets.UTF_8));
      monitor.applyBlock(at3, block3.block());
    } finally {
      System.setOut(original);
    }
    log.add(captured.toString(java.nio.charset.StandardCharsets.UTF_8));

    assertEquals(2L, ledger.currentEpoch(), "the fixture must actually cross into epoch 2");
    return ledger.rewardBalanceOf(RETURN_CRED);
  }

  /**
   * (+) The from-genesis boot returns the enacted action's deposit at the enactment boundary.
   *
   * <p>Before the fix this asserted {@code 0}: {@code buildRatifyMonitor} returned null under the
   * snapshot-only guard, nothing installed an enacted-ids source, and the deposit stayed out of the
   * return account until the action's own expiry — 100 epochs later on this fixture, e122/e124 on
   * magic-164.
   */
  @Test
  void aFromGenesisBootReturnsTheEnactedProposalDeposit() {
    java.util.List<String> enacted = new java.util.ArrayList<>();

    long returned = runToBoundary(true, enacted);

    assertEquals(
        DEPOSIT,
        returned,
        "the ENACTED action's 1e11 deposit must be credited to its return account at the"
            + " enactment boundary (epoch 2, after Conway entry's empty pulser) — this is the"
            + " sigma drift K-ENACTSEED names");
    assertEquals(
        2,
        enacted.size(),
        "and the monitor must name exactly that action as enacted (plus the captured log)");
    assertTrue(
        enacted.getLast().contains("RATIFY-monitor"),
        "the boundary must log the recurring-RATIFY line the RCA looked for and never found in"
            + " 4.0M lines of the live producer's log — its absence WAS the symptom. Saw: "
            + enacted.getLast());
  }

  /**
   * Conway entry installs an empty completed pulser (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Translation.hs:71-83}). Epoch-0 proposals therefore enact at epoch 2, not epoch 1, and
   * the deposit is returned at that later boundary.
   */
  @Test
  void eraEntryEmptyPulserEnactsAtEpochTwoNotEpochOne() {
    byte[] proposal = proposalBody();
    Governance.GovActionId action = new Governance.GovActionId(ConwayTx.txId(proposal), 0);
    LedgerState ledger = genesisLedger(action);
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
                standaloneTx(certsBody(true)),
                standaloneTx(proposal),
                standaloneTx(votesBody(action))));

    var block2 =
        SyntheticLeiosBlocks.v2Block(
            2, EPOCH_LENGTH + 5, block1.headerHash(), null, false, null, List.of());
    LedgerPoint at2 = new LedgerPoint(EPOCH_LENGTH + 5, block2.headerHash());
    tracker.applyBlock(at2, block2.block());
    assertEquals(
        List.of(),
        monitor.enactedIdsForEpoch(1L).stream().map(Governance.GovActionId::toString).toList(),
        "the era-entry pulser is empty, so the boundary into epoch 1 enacts nothing");
    monitor.applyBlock(at2, block2.block());

    var block3 =
        SyntheticLeiosBlocks.v2Block(
            3, 2 * EPOCH_LENGTH + 5, block2.headerHash(), null, false, null, List.of());
    LedgerPoint at3 = new LedgerPoint(2 * EPOCH_LENGTH + 5, block3.headerHash());
    tracker.applyBlock(at3, block3.block());
    assertEquals(
        List.of(action),
        monitor.enactedIdsForEpoch(2L),
        "epoch-0 votes are in the pulser frozen at the boundary into epoch 1, consumed at epoch 2");
    assertEquals(
        DEPOSIT,
        ledger.rewardBalanceOf(RETURN_CRED),
        "the deposit is returned at the enactment boundary, which is epoch 2");
  }

  /**
   * (−) The same fixture without the on-chain hot-key authorization. The committee member cannot
   * vote (a committee vote is cast under its HOT credential), the committee gate fails at quorum
   * 1/1, nothing is enacted, and the deposit is not returned.
   *
   * <p>This is what keeps the (+) case honest: it is the wiring that changed, not the ratification
   * rules, and an unratified action must still be left alone.
   */
  @Test
  void anUnratifiedActionKeepsItsDeposit() {
    java.util.List<String> enacted = new java.util.ArrayList<>();

    long returned = runToBoundary(false, enacted);

    assertEquals(
        0L, returned, "no committee hot key ⇒ no committee accept ⇒ no enactment ⇒ no return");
    assertEquals(1, enacted.size(), "the monitor must name NO enacted action (only the log)");
    assertTrue(
        enacted.getLast().contains("candidate enacts 0 action"),
        "…and say so: " + enacted.getLast());
  }

  /**
   * The narrower conway-genesis (only {@code govActionLifetime}, no voting thresholds) arms no
   * monitor at all. Ratifying against a DEFAULT threshold could enact a set the network did not,
   * and an enacted deposit is stake, so the seed is all-or-nothing: with no thresholds the deposit
   * falls back to the expiry return, which is late rather than wrong.
   */
  @Test
  void aConwayGenesisWithoutVotingThresholdsArmsNoMonitor() {
    ConwayGenesis partial = ConwayGenesis.parse("{\"govActionLifetime\": 30}");
    assertEquals(30L, partial.govActionLifetime(), "the sigma-8b lifetime is still read");
    assertTrue(!partial.ratifyCapable(), "…but it cannot seed RATIFY");

    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ledger.seedSnapshots(empty, empty, empty, 0L);
    LedgerStateTracker tracker =
        new LedgerStateTracker(ledger, EpochSchedule.forNetwork("preview"));
    var wiring =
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
            Optional.of(partial),
            Optional.empty());

    assertNull(wiring.ratifySeed(), "no thresholds ⇒ no seed");
    assertNull(
        FullNodeMain.buildRatifyMonitor(
            wiring.ratifySeed(), wiring.governanceTracker(), tracker, null, null, null),
        "…and therefore no monitor, rather than one ratifying against invented thresholds");
  }

  /**
   * {@code buildGovernance} consults {@code snapshotUtxo} only for presence (it decides whether
   * there is a ledger view to build a governance tracker over). This stub supplies that and nothing
   * else — any real call is a bug in the wiring, so it says so instead of returning a plausible
   * empty answer.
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
