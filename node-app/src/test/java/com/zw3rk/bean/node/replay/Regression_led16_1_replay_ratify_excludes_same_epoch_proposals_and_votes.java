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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for LED16-1: {@code GenesisStakingReplay.runEnactment} tallied the live {@code
 * governance.govState()} — including proposals tabled and votes cast during the epoch that just
 * ended — instead of the proposal/vote set frozen at the previous boundary (upstream's DRep pulser:
 * created at the boundary into {@code epoch - 1}, consumed one boundary later — {@code
 * Conway/Rules/Epoch.hs:308-318,376}, {@code DRepPulser.hs:417}).
 *
 * <p>(+) a {@code ParameterChange} tabled in epoch {@code E - 2} and committee-voted before the
 * {@code E - 2 -> E - 1} snapshot is ratified at the {@code E - 1 -> E} boundary. (-) a proposal
 * tabled during epoch {@code E - 1}, or a vote cast during epoch {@code E - 1} on a proposal tabled
 * in {@code E - 2}, is not counted at the {@code E - 1 -> E} boundary: it stays tabled and is
 * ratified at the next boundary instead.
 *
 * <p>The vehicle is a non-security {@code ParameterChange} ({@code {8: nOpt}}, TECHNICAL): in the
 * Conway bootstrap phase (served PV 9) the DRep gate auto-passes and SPOs have no say, so a single
 * elected committee member's hot-key Yes vote is the whole tally. 100-slot epochs; the frozen
 * snapshot is set reflectively to the tracker's post-boundary state, exactly what {@code
 * advanceEpochTo} now stores.
 */
final class Regression_led16_1_replay_ratify_excludes_same_epoch_proposals_and_votes {

  private static final EpochSchedule EPOCHS = EpochSchedule.fromGenesis(100);

  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String COLD_HEX = "aa".repeat(28);
  private static final String HOT_HEX = "bb".repeat(28);
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20,"
          + " \"plutusV3CostModel\": [1, 2, 3],"
          + " \"committee\": { \"members\": { \"keyHash-"
          + COLD_HEX
          + "\": 1000 }, \"threshold\": 0.5 } }";

  private static final Credential COLD = Credential.keyHash(HexFormat.of().parseHex(COLD_HEX));
  private static final Credential HOT = Credential.keyHash(HexFormat.of().parseHex(HOT_HEX));

  private record Harness(GenesisStakingReplay replay, LedgerState ls, GovernanceTracker gov) {}

  private static Harness harness() throws Exception {
    LedgerState ls = new LedgerState();
    GovernanceTracker gov = new GovernanceTracker();
    GenesisStakingReplay replay = new GenesisStakingReplay(ls, gov, EPOCHS);
    replay.seedGenesis();
    ls.seedPots(new Pots(0L, 1_000_000_000_000L, 0L));
    replay.enableSelfContainedRatify(
        ShelleyGenesis.parse(resource("/genesis/preview-shelley-genesis.json")),
        ALONZO_GENESIS,
        CONWAY_GENESIS,
        /* bootstrapEpoch */ 50L,
        /* conwayProtocolMajor */ 9L);
    // The hot-key authorization the replay would fold from an AuthorizeCommitteeHot cert.
    Field hotKeys = GenesisStakingReplay.class.getDeclaredField("committeeHotKeys");
    hotKeys.setAccessible(true);
    @SuppressWarnings("unchecked")
    Map<Credential, Credential> map = (Map<Credential, Credential>) hotKeys.get(replay);
    map.put(COLD, HOT);
    return new Harness(replay, ls, gov);
  }

  /** A tx body tabling one {@code ParameterChange {8: nOpt}} proposal (deposit 100,000,000). */
  private static byte[] proposalBody(long nOpt) {
    CborWriter update = new CborWriter().writeMapHeader(1);
    update.writeUInt(8).writeUInt(nOpt);
    CborWriter body = new CborWriter().writeMapHeader(1);
    body.writeUInt(20).writeArrayHeader(1); // proposal_procedures
    body.writeArrayHeader(4); // [deposit, reward_account, gov_action, anchor]
    body.writeUInt(100_000_000L);
    byte[] account = new byte[29];
    account[0] = (byte) 0xe1;
    body.writeBytes(account);
    body.writeArrayHeader(4).writeUInt(0).writeNull(); // ParameterChange tag + no prev
    body.writeEncoded(update.toByteArray());
    body.writeNull(); // no guardrail script
    body.writeNull(); // no rationale anchor
    return body.toByteArray();
  }

  /**
   * A tx body tabling a zero-coin {@code TreasuryWithdrawals} (a different RATIFY purpose than
   * {@code ParameterChange}, so enacting it never prunes a simultaneous {@code ParameterChange} as
   * a same-purpose sibling — the decoy for the tabled-during-{@code E - 1} case).
   */
  private static byte[] withdrawalBody() {
    CborWriter body = new CborWriter().writeMapHeader(1);
    body.writeUInt(20).writeArrayHeader(1); // proposal_procedures
    body.writeArrayHeader(4); // [deposit, reward_account, gov_action, anchor]
    body.writeUInt(100_000_000L);
    byte[] account = new byte[29];
    account[0] = (byte) 0xe1;
    body.writeBytes(account);
    body.writeArrayHeader(3).writeUInt(2); // TreasuryWithdrawals tag
    body.writeMapHeader(1);
    body.writeBytes(account);
    body.writeUInt(0); // zero withdrawal: always within the treasury bound
    body.writeNull(); // no guardrail script
    body.writeNull(); // no rationale anchor
    return body.toByteArray();
  }

  /** A tx body casting the committee hot key's Yes vote on {@code (txId, 0)}. */
  private static byte[] voteBody(byte[] proposalTxId) {
    CborWriter body = new CborWriter().writeMapHeader(1);
    body.writeUInt(19).writeMapHeader(1); // voting_procedures
    body.writeArrayHeader(2)
        .writeUInt(0) // CC_HOT_KEY
        .writeBytes(HexFormat.of().parseHex(HOT_HEX));
    body.writeMapHeader(1);
    body.writeArrayHeader(2).writeBytes(proposalTxId).writeUInt(0); // the gov action id
    body.writeArrayHeader(2).writeUInt(1).writeNull(); // [YES, no anchor]
    return body.toByteArray();
  }

  /** Table a proposal at {@code slot} (recording its tabling epoch) and return its id. */
  private static GovActionId table(Harness h, long nOpt, long slot) throws Exception {
    byte[] body = proposalBody(nOpt);
    h.gov().applyTxBody(body);
    GovActionId id = new GovActionId(ConwayTx.txId(body), 0);
    assertTrue(h.gov().govState().tabledProposals().containsKey(id), "proposal tabled");
    recordProposalTabling(h.replay(), slot);
    return id;
  }

  private static void vote(Harness h, GovActionId id) {
    h.gov().applyTxBody(voteBody(id.txId()));
    assertFalse(h.gov().govState().votesFor(id).isEmpty(), "committee vote recorded on " + id);
  }

  /**
   * Freeze the tracker's current proposal/vote set as the snapshot taken into {@code epoch} — what
   * {@code advanceEpochTo} stores at each boundary. A no-op where the snapshot fields do not exist
   * (pre-fix product code), so the valid-neighbour case also reads there.
   */
  private static void freeze(Harness h, long epoch) throws Exception {
    Field frozen;
    try {
      frozen = GenesisStakingReplay.class.getDeclaredField("frozenProposals");
    } catch (NoSuchFieldException preFix) {
      return;
    }
    frozen.setAccessible(true);
    frozen.set(h.replay(), h.gov().govState());
    Field frozenEpoch = GenesisStakingReplay.class.getDeclaredField("frozenProposalsEpoch");
    frozenEpoch.setAccessible(true);
    frozenEpoch.setLong(h.replay(), epoch);
  }

  private static void recordProposalTabling(GenesisStakingReplay replay, long slot)
      throws Exception {
    Method m = GenesisStakingReplay.class.getDeclaredMethod("recordProposalTabling", long.class);
    m.setAccessible(true);
    m.invoke(replay, slot);
  }

  private static void runEnactment(GenesisStakingReplay replay, long epoch) throws Exception {
    Method m = GenesisStakingReplay.class.getDeclaredMethod("runEnactment", long.class);
    m.setAccessible(true);
    m.invoke(replay, epoch);
  }

  @Test
  void votedBeforeTheSnapshotIsRatifiedAtTheNextBoundary() throws Exception {
    Harness h = harness();
    // Tabled in epoch 1 (E - 2) and voted before the snapshot into epoch 2.
    GovActionId id = table(h, 500L, 150L);
    vote(h, id);
    assertEquals(1L, h.replay().tablingEpochs().get(id), "tabled in epoch 1");
    freeze(h, 2L);

    runEnactment(h.replay(), 3L);

    assertFalse(
        h.gov().govState().tabledProposals().containsKey(id),
        "a proposal voted before the snapshot is enacted and pruned at the next boundary");
    assertFalse(
        h.replay().tablingEpochs().containsKey(id), "an enacted proposal leaves the tabling map");
  }

  @Test
  void tabledDuringTheJustEndedEpochWaitsForTheNextBoundary() throws Exception {
    Harness h = harness();
    // A decoy (another RATIFY purpose) tabled in epoch 1 and voted: the snapshot into epoch 2
    // is non-empty and the boundary into epoch 3 does real work.
    byte[] decoyBody = withdrawalBody();
    h.gov().applyTxBody(decoyBody);
    GovActionId decoy = new GovActionId(ConwayTx.txId(decoyBody), 0);
    assertTrue(h.gov().govState().tabledProposals().containsKey(decoy), "decoy tabled");
    recordProposalTabling(h.replay(), 150L);
    vote(h, decoy);
    freeze(h, 2L);
    // Tabled during epoch 2 (E - 1), after the snapshot was taken.
    GovActionId id = table(h, 500L, 250L);
    vote(h, id);
    assertEquals(2L, h.replay().tablingEpochs().get(id), "tabled in epoch 2");

    runEnactment(h.replay(), 3L);

    assertFalse(
        h.gov().govState().tabledProposals().containsKey(decoy), "the decoy is enacted at epoch 3");
    assertTrue(
        h.gov().govState().tabledProposals().containsKey(id),
        "a proposal tabled during the just-ended epoch is not counted at this boundary");
    assertTrue(
        h.replay().tablingEpochs().containsKey(id),
        "it keeps its tabling epoch for the next boundary");

    // The snapshot into epoch 3 now carries it: ratified at the epoch 3 -> 4 boundary.
    freeze(h, 3L);
    runEnactment(h.replay(), 4L);
    assertFalse(
        h.gov().govState().tabledProposals().containsKey(id),
        "it is enacted once a snapshot carries it");
  }

  @Test
  void votedDuringTheJustEndedEpochWaitsForTheNextBoundary() throws Exception {
    Harness h = harness();
    // Tabled in epoch 1 (E - 2) but voted only during epoch 2 (E - 1), after the snapshot.
    GovActionId id = table(h, 500L, 150L);
    freeze(h, 2L);
    vote(h, id);

    runEnactment(h.replay(), 3L);

    assertTrue(
        h.gov().govState().tabledProposals().containsKey(id),
        "a vote cast after the snapshot is not counted at this boundary");

    // The snapshot into epoch 3 carries the vote: ratified at the epoch 3 -> 4 boundary.
    freeze(h, 3L);
    runEnactment(h.replay(), 4L);
    assertFalse(
        h.gov().govState().tabledProposals().containsKey(id),
        "it is enacted once a snapshot carries its vote");
  }

  private static String resource(String path) throws IOException {
    try (InputStream in =
        Regression_led16_1_replay_ratify_excludes_same_epoch_proposals_and_votes.class
            .getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
