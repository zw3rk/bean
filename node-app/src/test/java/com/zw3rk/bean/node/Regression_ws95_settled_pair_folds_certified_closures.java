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

import static com.zw3rk.bean.node.Ws39SettledFixtures.credential;
import static com.zw3rk.bean.node.Ws39SettledFixtures.filled;
import static com.zw3rk.bean.node.Ws39SettledFixtures.govBytes;
import static com.zw3rk.bean.node.Ws39SettledFixtures.sigmaBytes;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS95 (1). A TRUST resume restores σ and governance from the settled checkpointer's own pair. That
 * pair folded each settled block RB-only, so on a Leios net it missed every certified Endorser
 * Block closure the live pair folded, and the checkpoint was resumed from without them.
 *
 * <p>Upstream applies the closure a CertRB certifies whenever it applies the block, fresh or
 * replayed from disk: resolve the closure from the LeiosDb, apply it onto the parent's unticked
 * state, then {@code tickThenApply}/{@code tickThenReapply} the block (ouroboros-consensus {@code
 * 27fa649} {@code Storage/LedgerDB/Forker.hs:651-662} apply, {@code :574-594} reapply). The settled
 * pair must do the same, from the same EB store, with the closure before the tick (WS92 A, WS94 a).
 *
 * <p>The live side is the production shape: {@code buildGovernance} + {@code buildRatifyMonitor}
 * over {@code NodeBootstrap.composeFollowSink}, governance and σ each behind the certified-EB
 * decorator. b0 tables a ParameterChange of {@code govActionLifetime} 100 → 50 that is enacted
 * entering epoch 2; b2 certifies EB1 inside epoch 1; b4 certifies EB2 and OPENS epoch 2, so its
 * closure belongs to epoch 1 under lifetime 100 while b4's own transactions see 50.
 */
final class Regression_ws95_settled_pair_folds_certified_closures {

  private static final long EPOCH = 86_400L; // preview's linear schedule
  private static final long DEPOSIT = 100_000_000_000L;
  private static final byte[] CC_COLD = filled(28, 0xC0);
  private static final byte[] CC_HOT = filled(28, 0xC1);
  private static final byte[] DREP = filled(28, 0xD0);
  private static final byte[] DREP_DELEGATOR = filled(28, 0xD1);
  private static final byte[] RETURN_STAKE = filled(28, 0x11);
  private static final Credential RETURN_CRED = Credential.keyHash(RETURN_STAKE);
  private static final byte[] EB1 = filled(32, 0xE1);
  private static final byte[] EB2 = filled(32, 0xE2);

  private static final byte[] PROPOSAL_A = infoProposalTx(0xA1, 0);
  private static final byte[] PROPOSAL_B = infoProposalTx(0xB1, 3_000_000L);

  /** One chain: block i at {@code points[i]}, with the closure each EB announced. */
  private record Chain(
      ChainDb db, List<LedgerPoint> points, EbFoldingBlockSink.ClosureResolver eb) {}

  private static Chain chain(Path dir) {
    byte[] lifetimeChange = parameterChangeTx();
    Governance.GovActionId change = new Governance.GovActionId(ConwayTx.txId(lifetimeChange), 0);
    long[] slots = {10, EPOCH + 5, EPOCH + 10, 2 * EPOCH - 5, 2 * EPOCH + 5, 2 * EPOCH + 10};
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    List<LedgerPoint> points = new ArrayList<>();
    byte[] prev = filled(32, 0);
    for (int i = 0; i < slots.length; i++) {
      List<byte[]> txs =
          i == 0
              ? List.of(rbTx(certsTx()), rbTx(lifetimeChange), rbTx(votesTx(change)))
              : List.of();
      byte[] announce =
          i == 1
              ? SyntheticLeiosBlocks.announcement(EB1, 1000)
              : i == 3 ? SyntheticLeiosBlocks.announcement(EB2, 1000) : null;
      boolean certified = i == 2 || i == 4;
      SyntheticLeiosBlocks.Built b =
          SyntheticLeiosBlocks.v2Block(
              i,
              slots[i],
              prev,
              announce,
              certified,
              certified ? SyntheticLeiosBlocks.wellFormedCertificate() : null,
              txs);
      db.addBlock(
          new ChainDb.Block(
              i, slots[i], b.headerHash(), prev, new byte[] {(byte) 0x80}, b.block()));
      points.add(new LedgerPoint(slots[i], b.headerHash()));
      prev = b.headerHash();
    }
    db.awaitSettled();
    Map<Long, List<byte[]>> closures =
        Map.of(
            slots[1], List.of(standaloneTx(PROPOSAL_A)),
            slots[3], List.of(standaloneTx(PROPOSAL_B)));
    EbFoldingBlockSink.ClosureResolver eb =
        (slot, hash) ->
            (slot == slots[1] && Arrays.equals(hash, EB1))
                    || (slot == slots[3] && Arrays.equals(hash, EB2))
                ? Optional.of(closures.get(slot))
                : Optional.empty();
    return new Chain(db, points, eb);
  }

  /** The live pair and its composite, wired as a Leios boot wires them. */
  private record Live(
      LedgerStateTracker sigma,
      GovernanceTracker gov,
      RatifyMonitor monitor,
      LedgerStage.SettledArm arm,
      BlockSink sink) {}

  private static Live live(Path dir, Chain chain) {
    return live(dir, chain, chain.eb());
  }

  /** As above, the live folds resolving closures from {@code liveClosures}. */
  private static Live live(Path dir, Chain chain, EbFoldingBlockSink.ClosureResolver liveClosures) {
    LedgerStateTracker sigma = sigma();
    FullNodeMain.GovernanceWiring wiring =
        FullNodeMain.buildGovernance(
            null,
            null,
            "preview",
            new LedgerPoint(0L, filled(32, 0)),
            false,
            new Ws56GenesisChainFixtures.InertUtxo(),
            Optional.empty(),
            null,
            null,
            () -> sigma.ledgerState().pots().map(p -> p.treasury()).orElse(0L),
            Optional.of(conwayGenesis()),
            Optional.empty());
    GovernanceTracker gov = wiring.governanceTracker();
    gov.onDRepProtocolMajor(
        major ->
            sigma.setDRepDelegationProtocolMajor(major, gov.delegationState().registeredDReps()));
    RatifyMonitor monitor =
        FullNodeMain.buildRatifyMonitor(wiring.ratifySeed(), gov, sigma, null, null, null);
    assertNotNull(monitor, "fixture: the conway-genesis seed arms the monitor");
    GovernanceTracker settledGov =
        new GovernanceTracker(
            GovState.EMPTY,
            VoteDelegationState.EMPTY,
            EpochSchedule.forNetwork("preview")::epochOf,
            wiring.liveGovActionLifetime());
    LedgerStage.SettledArm arm =
        LedgerStage.armSettledPair(
            sigma,
            gov,
            sigma(),
            settledGov,
            OptionalInt.empty(),
            dir,
            Ws39SettledFixtures.SEED,
            LedgerStage.settledClosureFold(chain.eb(), hash -> Optional.empty()));
    BlockSink composite =
        NodeBootstrap.composeFollowSink(
            new Ws56GenesisChainFixtures.InertUtxo(),
            null,
            new EbFoldingBlockSink(gov, liveClosures),
            null,
            null,
            new EbFoldingBlockSink(sigma, liveClosures),
            null,
            monitor,
            null,
            null);
    return new Live(sigma, gov, monitor, arm, arm.bracket().apply(composite));
  }

  /**
   * (+) The checkpoint at the settled CertRB that opens epoch 2 equals the live pair (the cold fold
   * from the seed) byte for byte, and a TRUST resume from it folds on to the live pair's tip.
   */
  @Test
  void theCheckpointCarriesTheCertifiedClosures(@TempDir Path dir) {
    Chain chain = chain(dir.resolve("chain"));
    try (ChainDb db = chain.db()) {
      Live live = live(dir, chain);
      byte[][] atSettled = new byte[2][];
      Ws39SettledFixtures.follow(
          db,
          live.sink(),
          at -> {
            atSettled[0] = sigmaBytes(live.sigma());
            atSettled[1] = govBytes(live.gov());
          });
      Governance.GovActionId a = new Governance.GovActionId(ConwayTx.txId(PROPOSAL_A), 0);
      Governance.GovActionId b = new Governance.GovActionId(ConwayTx.txId(PROPOSAL_B), 0);
      GovState.ProposalMeta liveB = live.gov().govState().proposalMeta(b).orElseThrow();
      assertAll(
          "fixture: the live pair folded both closures, EB2's in epoch 1 under lifetime 100",
          () -> assertTrue(live.gov().govState().proposalMeta(a).isPresent()),
          () -> assertEquals(1, liveB.proposedIn()),
          () -> assertEquals(101, liveB.expiresAfter()),
          () -> assertTrue(live.sigma().ledgerState().proposalDeposits().containsKey(b)),
          () ->
              assertEquals(
                  50,
                  live.monitor().currentGovActionLifetime(),
                  "fixture: lifetime 50 is in force entering epoch 2"));

      LedgerPoint settled = chain.points().get(4);
      Ws39SettledFixtures.writeEtaCheckpoint(dir, settled);
      assertTrue(live.arm().checkpointer().advance(db).isPresent());
      LedgerCheckpoint written = LedgerCheckpointStore.load(dir).orElseThrow();
      GovStateCheckpointCodec.GovStateCheckpoint gc =
          GovStateCheckpointCodec.decode(written.governance());
      assertAll(
          () ->
              assertEquals(
                  Optional.of(101L),
                  gc.gov().proposalMeta(b).map(GovState.ProposalMeta::expiresAfter),
                  "EB2's proposal expires where the live fold said"),
          () -> assertArrayEquals(atSettled[1], written.governance(), "gov equals the live pair's"),
          () -> assertArrayEquals(atSettled[0], written.sigma(), "σ equals the live pair's"));

      // TRUST: resume from the checkpoint and fold the rest; it reaches the live pair's tip.
      LedgerState restored = new LedgerState();
      restored.restore(LedgerStateCheckpointCodec.decode(written.sigma()));
      LedgerStateTracker resumedSigma =
          new LedgerStateTracker(restored, EpochSchedule.forNetwork("preview"));
      GovernanceTracker resumedGov =
          new GovernanceTracker(
              gc.gov(),
              gc.voteDelegation(),
              EpochSchedule.forNetwork("preview")::epochOf,
              () -> 50L);
      LedgerPoint tip = chain.points().get(5);
      byte[] tipBlock = db.get(tip.hash()).orElseThrow().body();
      resumedSigma.applyBlock(tip, tipBlock);
      resumedGov.applyBlock(tip, tipBlock);
      assertArrayEquals(govBytes(live.gov()), govBytes(resumedGov), "resumed gov = cold fold");
      assertArrayEquals(sigmaBytes(live.sigma()), sigmaBytes(resumedSigma), "resumed σ = cold");
    }
  }

  /**
   * (−) The live pair did not hold EB2's closure at b4, so (CN26, OWNER 2026-12-06) it HELD b4
   * instead of applying it body-only, and the store holds the closure now. The settled pair must
   * not fold what the live pair did not: it writes no checkpoint at or past that CertRB, rather
   * than one that disagrees with the live UTxO and σ.
   */
  @Test
  void aClosureTheLivePairDidNotFoldStopsTheCheckpoint(@TempDir Path dir) {
    Chain chain = chain(dir.resolve("chain"));
    long eb2Announce = chain.points().get(3).slot();
    EbFoldingBlockSink.ClosureResolver liveMissedEb2 =
        (slot, hash) -> slot == eb2Announce ? Optional.empty() : chain.eb().resolve(slot, hash);
    try (ChainDb db = chain.db()) {
      Live live = live(dir, chain, liveMissedEb2);
      org.junit.jupiter.api.Assertions.assertThrows(
          com.zw3rk.bean.node.leios.LeiosClosureNotHeldException.class,
          () -> Ws39SettledFixtures.follow(db, live.sink(), at -> {}));
      Governance.GovActionId b = new Governance.GovActionId(ConwayTx.txId(PROPOSAL_B), 0);
      assertTrue(
          live.gov().govState().proposalMeta(b).isEmpty(), "fixture: live held b4, folded no b");

      Ws39SettledFixtures.writeEtaCheckpoint(dir, chain.points().get(4));
      assertTrue(live.arm().checkpointer().advance(db).isEmpty(), "no checkpoint at b4");
      assertTrue(LedgerCheckpointStore.load(dir).isEmpty());
    }
  }

  // ---- fixture ---------------------------------------------------------------------------------

  /** Epoch 0; the DRep's delegator holds 1 ADA of rewards; the return account is registered. */
  private static LedgerStateTracker sigma() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    ls.seedDelegations(new HashMap<>(Map.of(RETURN_CRED, filled(28, 0x99))));
    ls.seedRewards(Map.of(Credential.keyHash(DREP_DELEGATOR), 1_000_000L));
    ls.seedGovActionLifetime(100L); // live-tabled deposits are tracked (#158)
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /** One committee member at quorum 1/1; only the DRep governance group threshold binds. */
  private static com.zw3rk.bean.node.genesis.ConwayGenesis conwayGenesis() {
    return com.zw3rk.bean.node.genesis.ConwayGenesis.parse(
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

  /** {@code { 0: [], 1: [], 2: fee }} plus {@code extraKeys} key/value pairs. */
  private static CborWriter txBody(int extraKeys, long fee) {
    return new CborWriter()
        .writeMapHeader(3 + extraKeys)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(fee);
  }

  /** auth_committee_hot, reg_drep, vote_deleg: what the voters need before they can vote. */
  private static byte[] certsTx() {
    CborWriter w = txBody(1, 0).writeUInt(4).writeArrayHeader(3);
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

  private static byte[] rewardAccount() {
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0;
    System.arraycopy(RETURN_STAKE, 0, rewardAccount, 1, 28);
    return rewardAccount;
  }

  /** A 1e11-deposit ParameterChange of govActionLifetime to 50 (DRep governance group only). */
  private static byte[] parameterChangeTx() {
    CborWriter w = txBody(1, 0).writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4)
        .writeUInt(DEPOSIT)
        .writeBytes(rewardAccount())
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeNull()
        .writeMapHeader(1)
        .writeUInt(29)
        .writeUInt(50)
        .writeNull()
        .writeArrayHeader(2)
        .writeText("u")
        .writeBytes(filled(32, 2));
    return w.toByteArray();
  }

  /** A 1e11-deposit InfoAction, anchor varied by {@code tag}, paying {@code fee}. */
  private static byte[] infoProposalTx(int tag, long fee) {
    CborWriter w = txBody(1, fee).writeUInt(20).writeArrayHeader(1);
    w.writeArrayHeader(4)
        .writeUInt(DEPOSIT)
        .writeBytes(rewardAccount())
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeText("u" + tag)
        .writeBytes(filled(32, tag));
    return w.toByteArray();
  }

  /** The committee hot key and the DRep vote Yes on {@code action}. */
  private static byte[] votesTx(Governance.GovActionId action) {
    CborWriter w = txBody(1, 0).writeUInt(19).writeMapHeader(2);
    vote(w, 0, CC_HOT, action);
    vote(w, 2, DREP, action);
    return w.toByteArray();
  }

  private static void vote(CborWriter w, int role, byte[] hash, Governance.GovActionId action) {
    w.writeArrayHeader(2).writeUInt(role).writeBytes(hash);
    w.writeMapHeader(1)
        .writeArrayHeader(2)
        .writeBytes(action.txId())
        .writeUInt(action.index())
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeNull();
  }

  /** A ranking-block transaction {@code [body, wits, aux]}. */
  private static byte[] rbTx(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeNull()
        .toByteArray();
  }

  /** The EB wire form: a standalone transaction {@code [body, wits, is_valid, aux]}. */
  private static byte[] standaloneTx(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
