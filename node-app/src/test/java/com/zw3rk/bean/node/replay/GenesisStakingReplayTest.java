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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovAction;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.Inputs;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Increment 8 / the composition keystone (lode/plan/staking-ledger-from-genesis.md #46): {@link
 * GenesisStakingReplay} drives the stake fold + governance fold + epoch-boundary snapshot rotation
 * from an empty genesis seed, in one place.
 */
final class GenesisStakingReplayTest {

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in = GenesisStakingReplayTest.class.getResourceAsStream("/block/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture /block/" + name);
      }
      return in.readAllBytes();
    }
  }

  // ---- epoch-boundary snapshot rotation from genesis (isolated, no block needed) --------------

  @Test
  void advanceEpochToRotatesSnapshotsAcrossBoundaries() {
    LedgerState ls = new LedgerState();
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, new GovernanceTracker(), epochs);

    replay.seedGenesis(); // empty mark/set/go at epoch 0
    assertEquals(0L, ls.currentEpoch(), "genesis seeded at epoch 0");

    // Advancing to a slot three epochs in rotates the (empty) snapshots three times.
    replay.advanceEpochTo(epochs.firstSlotOf(3));
    assertEquals(3L, ls.currentEpoch(), "crossed three epoch boundaries");
  }

  @Test
  void seedGenesisArmsThePoolDistribution() {
    // The from-genesis unblock the whole milestone turns on: a fresh LedgerState has snapshots ==
    // null, so poolDistributionForEpoch (the per-pool stake LiveRatifyInputs / RatifyMonitor
    // consume) is empty — RATIFY cannot run (LiveRatifyInputs.assemble blocks). Seeding the genesis
    // epoch makes it present, so the RATIFY inputs are armed without a snapshot bootstrap.
    assertTrue(
        new LedgerState().poolDistributionForEpoch(0L).isEmpty(),
        "snapshots == null → no distribution → RATIFY blocked");

    LedgerState ls = new LedgerState();
    new GenesisStakingReplay(ls, new GovernanceTracker(), EpochSchedule.forNetwork("preview"))
        .seedGenesis();
    assertTrue(
        ls.poolDistributionForEpoch(0L).isPresent(),
        "genesis seed arms the pool distribution (no snapshots == null block)");
  }

  @Test
  void advanceEpochToIsNoOpBeforeGenesisIsSeeded() {
    LedgerState ls = new LedgerState(); // unseeded → currentEpoch == -1
    GenesisStakingReplay replay =
        new GenesisStakingReplay(ls, new GovernanceTracker(), EpochSchedule.forNetwork("preview"));

    replay.advanceEpochTo(10_000_000L); // must not tick a state with no snapshots
    assertEquals(-1L, ls.currentEpoch());
  }

  // A minimal served-pparams CBOR array: 13 entries, idx 12 = protocol version [10, 0] (the same
  // fixture RatifyMonitorTest uses — enough for enactForEpoch to read thresholds on an empty gov).
  private static final byte[] PPARAMS =
      HexFormat.of().parseHex("8D000000000000000000000000820A00");

  // ---- self-contained served-pparams seed from genesis (P4, no external --pparams) ------------

  @Test
  void selfContainedRatifyDerivesTheServedPparamsFromGenesis() throws IOException {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    GenesisStakingReplay replay =
        new GenesisStakingReplay(new LedgerState(), new GovernanceTracker(), epochs);
    replay.seedGenesis();
    ShelleyGenesis shelley =
        ShelleyGenesis.parse(
            new String(
                GenesisStakingReplayTest.class
                    .getResourceAsStream("/genesis/preview-shelley-genesis.json")
                    .readAllBytes(),
                StandardCharsets.UTF_8));
    String alonzo = "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
    String conway =
        "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
            + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20 }";

    replay.enableSelfContainedRatify(shelley, alonzo, conway, 100L, 11L);

    // The served pparams were DERIVED from genesis (no external --pparams): Shelley scalars + the
    // Alonzo/Conway hard-fork additions + the supplied Conway protocol version.
    PParamsScalars f = PParamsScalars.decode(replay.currentPParams());
    assertEquals(44L, f.scalars().get("txFeePerByte"), "Shelley seed");
    assertEquals(5000L, f.scalars().get("maxValueSize"), "Alonzo hard-fork addition");
    assertEquals(
        100_000_000_000L, f.scalars().get("govActionDeposit"), "Conway hard-fork addition");
    assertEquals(20L, f.scalars().get("dRepActivity"), "Conway hard-fork addition");
    assertEquals(11L, f.protocolMajor(), "supplied deployed-Conway protocol version");
  }

  // ---- recurring-enactment tick: track served pparams from genesis (#42, the flip's behavior) ---

  @Test
  void recurringEnactmentTracksServedPparamsFromGenesis() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    LedgerState ls = new LedgerState();
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, new GovernanceTracker(), epochs);
    replay.seedGenesis(); // epoch 0
    replay.enableRatify(PPARAMS, Map.of(), Ratio.ZERO, 30L, /* bootstrap */ 0L);

    replay.advanceEpochTo(epochs.firstSlotOf(3)); // cross boundaries into epoch 3

    // The recurring enactment ran at each boundary (epochs 1,2,3); an empty gov state enacts nothing
    // so the served pparams are threaded forward unchanged — the flip's no-change path, from genesis.
    assertEquals(3L, ls.currentEpoch());
    assertArrayEquals(PPARAMS, replay.currentPParams(), "no proposals ⇒ served pparams unchanged");
    assertNotNull(replay.lastCandidate(), "a candidate was produced each boundary");
    assertTrue(replay.lastCandidate().enactedIds().isEmpty(), "empty gov ⇒ nothing enacted");
  }

  // ---- committee evolution: an enacted UpdateCommittee refreshes the committee (#55) ------------

  private static byte[] f28(int b) {
    byte[] a = new byte[28];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void enactedUpdateCommitteeEvolvesTheCommittee() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    GenesisStakingReplay replay =
        new GenesisStakingReplay(new LedgerState(), new GovernanceTracker(), epochs);
    Credential coldA = Credential.keyHash(f28(0xA1));
    Credential coldB = Credential.keyHash(f28(0xB1));
    Credential coldC = Credential.keyHash(f28(0xC1));
    // Seed a 2-member committee (A, B), both expiring at epoch 100, quorum 1/2.
    replay.enableRatify(PPARAMS, Map.of(coldA, 100L, coldB, 100L), Ratio.of(1, 2), 30L, 0L);

    // An enacted UpdateCommittee: remove A, add C (term-end 300), set quorum 2/3.
    GovAction.UpdateCommittee uc =
        new GovAction.UpdateCommittee(
            Optional.empty(),
            List.of(coldA),
            List.of(new Governance.CommitteeMember(coldC, 300L)),
            new Governance.UnitInterval(BigInteger.valueOf(2), BigInteger.valueOf(3)));
    replay.foldIfUpdateCommittee(uc);

    assertEquals(Map.of(coldB, 100L, coldC, 300L), replay.committeeMembers(), "A removed, C added");
    assertEquals(Ratio.of(2, 3), replay.committeeThreshold(), "quorum updated");

    // A non-UpdateCommittee action is a no-op.
    replay.foldIfUpdateCommittee(new GovAction.InfoAction());
    assertEquals(Map.of(coldB, 100L, coldC, 300L), replay.committeeMembers(), "unchanged");
  }

  // ---- reward-bearing tick from genesis (#42) --------------------------------------------------

  @Test
  void rewardBearingTickRunsFromGenesis() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    LedgerState ls = new LedgerState();
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, new GovernanceTracker(), epochs);
    replay.seedGenesis(); // epoch 0 + empty snapshots
    long reserves = 30_000_000_000_000_000L;
    replay.enableRewards(
        20L, // 1/f (active-slot coefficient inverse)
        86_400L, // epoch length (slots)
        45_000_000_000_000_000L, // max ADA supply
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.ZERO, 500L), // rho, tau, a0, nOpt
        new Pots(0L, reserves, 0L)); // treasury, reserves, fees

    replay.advanceEpochTo(epochs.firstSlotOf(2)); // two boundaries with the reward-bearing tick

    assertEquals(2L, ls.currentEpoch());
    assertTrue(ls.pots().isPresent(), "pots seeded + carried through the reward-bearing tick");
    // No blocks were produced ⇒ efficiency 0 ⇒ no monetary expansion ⇒ reserves unchanged.
    assertEquals(reserves, ls.pots().get().reserves(), "0 blocks ⇒ no expansion drawn from reserves");
  }

  // ---- proposal-expiry tracking (RATIFY best-effort input #48) ---------------------------------

  @Test
  void tracksTablingEpochForEveryTabledProposal() throws IOException {
    LedgerState ls = new LedgerState();
    GovernanceTracker gov = new GovernanceTracker();
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, gov, epochs);

    long slot = epochs.firstSlotOf(7) + 5; // a slot squarely in epoch 7
    replay.applyBlock(new LedgerPoint(slot, new byte[32]), fixture("preview-conway-block-txs.cbor"));

    // Invariant: every currently-tabled proposal has a recorded tabling epoch (== this block's
    // epoch), and there are no stale extras — robust whether or not this block tabled proposals.
    var tabled = gov.govState().tabledProposals().keySet();
    assertEquals(tabled, replay.tablingEpochs().keySet(), "every tabled proposal tracked, no extras");
    for (var id : tabled) {
      assertEquals(7L, replay.tablingEpochs().get(id), "tabled in epoch 7");
      assertEquals(7L + 30L, replay.expiresAfter(id, 30L), "expires at tablingEpoch + govActionLifetime");
    }
    // An unknown proposal id has no recorded tabling epoch.
    assertEquals(0L, replay.expiresAfter(new GovActionId(new byte[32], 99), 30L));
  }

  @Test
  void bestEffortInputsCarriesCommitteeExpiryAndNoDrepExpired() throws IOException {
    LedgerState ls = new LedgerState();
    GovernanceTracker gov = new GovernanceTracker();
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, gov, epochs);
    replay.applyBlock(
        new LedgerPoint(epochs.firstSlotOf(7) + 5, new byte[32]),
        fixture("preview-conway-block-txs.cbor"));

    CommitteeState committee = new CommitteeState(List.of(), Ratio.ZERO, false, false);
    Inputs inputs = replay.bestEffortInputs(30L, committee);

    assertEquals(committee, inputs.committee(), "committee passed through verbatim");
    assertFalse(
        inputs.dRepExpired().test(Credential.keyHash(new byte[28])), "best-effort: no DRep expired");
    assertEquals(
        0L,
        inputs.expiresAfter().applyAsLong(new GovActionId(new byte[32], 99)),
        "unknown proposal has no expiry");
    // The live distributions are placeholders here (RatifyMonitor replaces them via assemble).
    assertEquals(0L, inputs.totalActiveStake());
    assertTrue(inputs.spoStakes().isEmpty());
    // Any tabled proposal's expiry is wired to the tracked tabling epoch (7) + lifetime (30).
    for (var id : gov.govState().tabledProposals().keySet()) {
      assertEquals(37L, inputs.expiresAfter().applyAsLong(id));
    }
  }

  // ---- composition: one block folds BOTH stake and governance from empty ----------------------

  @Test
  void applyBlockFoldsStakeAndGovernanceFromEmpty() throws IOException {
    LedgerState ls = new LedgerState(); // unseeded → epoch advance is a no-op; we test the fold
    GovernanceTracker gov = new GovernanceTracker();
    GenesisStakingReplay replay =
        new GenesisStakingReplay(ls, gov, EpochSchedule.forNetwork("preview"));

    byte[] raw = fixture("preview-conway-block-txs.cbor");
    replay.applyBlock(new LedgerPoint(0L, new byte[32]), raw);

    // Stake side: the block's producing pool was recorded.
    String issuer = HexFormat.of().formatHex(BlockHeader.issuerPoolId(SegwitBlock.decode(raw).header()));
    assertEquals(1L, ls.blocksThisEpochOf(issuer), "stake fold recorded the producer");
    // Governance side: the gov fold ran (state remains accessible — both sinks consumed the block).
    assertNotNull(gov.govState(), "governance fold produced a state");
  }
}
