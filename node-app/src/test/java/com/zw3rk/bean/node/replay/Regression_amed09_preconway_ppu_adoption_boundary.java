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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for A-MED-09 — the pre-Conway (Shelley→Babbage) protocol-parameter update was
 * adopted at the <b>wrong epoch boundary</b>.
 *
 * <p><b>What the {@code update} field's epoch means.</b> Upstream {@code
 * Cardano.Ledger.Shelley.Rules.Ppup} ({@code ppupTransitionNonEmpty}) destructures the signal as
 * {@code Just (Update (ProposedPPUpdates pup) te)} and then, per submission window,
 *
 * <pre>
 *   -- tooLate = firstSlotNextEpoch - 2 * stabilityWindow
 *   if slot &lt; tooLate
 *     then currentEpoch     == te ?! PPUpdateWrongEpoch …  -- main window → `proposals`
 *     else currentEpoch + 1 == te ?! PPUpdateWrongEpoch …  -- late window → `futureProposals`
 * </pre>
 *
 * so {@code te} is <em>not</em> the epoch the change takes effect in: it is the epoch the proposal
 * <b>votes in</b> (upstream's {@code VoteForThisEpoch} / {@code VoteForNextEpoch}). UPEC tallies
 * {@code proposals} at the end of that epoch ({@code Upec.hs}: {@code votedValue pup pp quorum},
 * then {@code Epoch.hs} sets {@code curPParamsEpochStateL .~ pp'}), and {@code Newpp.hs}'s {@code
 * updatePpup} promotes {@code futureProposals} into {@code proposals} at that same boundary. So in
 * <b>both</b> windows the adopted value is in force from {@code te + 1} — the late-window proposal
 * simply waits one boundary longer in {@code futureProposals}.
 *
 * <p><b>The defect.</b> {@code GenesisStakingReplay} keyed its pending map by {@code te} itself and
 * drained it at the boundary <em>entering</em> {@code te}: {@code applyBlock} runs {@code
 * advanceEpochTo} (which drains) <em>before</em> {@code foldPreConwayUpdates} (which records), so a
 * main-window update (te == e) was recorded under an already-drained key and <b>never applied at
 * all</b> — the finalized self-contained Conway seed kept the Shelley-genesis values instead of the
 * deployed Babbage ones. A late-window update (te == e+1) was applied entering {@code te}, i.e.
 * <b>one epoch early</b>. {@code ChainDerivedCostModels} shared the misreading, so a cost-model PPU
 * became active <em>mid-epoch</em> — blocks in the proposing epoch were phase-2-evaluated under a
 * cost model the chain had not yet enacted.
 *
 * <p><b>The fixture is real.</b> {@code preview-alonzo-block-update.cbor} is a Preview Alonzo block
 * at slot 86600 (Preview: 86400-slot epochs from genesis ⇒ epoch 1) whose transaction carries a
 * real {@code update}: all <b>seven</b> Preview genesis delegates (exactly the {@code genDelegs} of
 * {@code preview-shelley-genesis.json}, whose {@code updateQuorum} is 5) proposing the identical
 * {@code {12: 0/1}} — {@code d = 0} — with the update's epoch field {@code = 1}. A real chain
 * therefore confirms the vote-epoch reading directly: the block sits in epoch 1 and its update
 * says 1. The tests rewrite only the seven verbatim {@code protocol_param_update} values (and, for
 * the late-window case, the one epoch byte) so the proposal moves a parameter this replay actually
 * tracks; the quorum, the genesis keys, the header and every other field stay as they are on chain.
 */
final class Regression_amed09_preconway_ppu_adoption_boundary {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  /** The fixture block's real slot — Preview epoch 1 (86400 … 172799). */
  private static final long UPDATE_BLOCK_SLOT = 86_600L;

  /**
   * The fixture's real per-genesis-key {@code protocol_param_update}: {@code {12: tag30([0,1])}} —
   * the {@code d} (decentralisation) parameter set to 0. Seven byte-identical copies, one per
   * genesis delegate. {@code d} is a rational, so it is not part of the scalar surface the seed
   * serializes; the tests swap it for a scalar the seed does track.
   */
  private static final byte[] REAL_D_PPUPDATE = HexFormat.of().parseHex("a10cd81e820001");

  /**
   * A {@code protocol_param_update} proposing {@code {2: 90112}} — {@code maxBlockBodySize}, the
   * value actually deployed pre-Conway (Preview's Shelley genesis has 65536).
   */
  private static final byte[] MAX_BLOCK_BODY_90112 = HexFormat.of().parseHex("a1021a00016000");

  private static final long GENESIS_MAX_BLOCK_BODY_SIZE = 65_536L;
  private static final long PROPOSED_MAX_BLOCK_BODY_SIZE = 90_112L;

  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20,"
          + " \"plutusV3CostModel\": [1, 2, 3] }";

  // ── the self-contained seed: a main-window update must be adopted (it never was) ───────────────

  @Test
  void mainWindowUpdateIsInForceFromTheEpochAfterItVotes() throws IOException {
    byte[] block = rewriteUpdate(MAX_BLOCK_BODY_90112, /* votes in epoch */ 1);

    // The rewritten block is still a genuine quorum-bearing update: seven genesis keys, epoch 1.
    PreConwayPParamUpdate.Proposals proposals = updateOf(block);
    assertEquals(7, proposals.byGenesisKey().size(), "all seven Preview genesis delegates propose");
    assertEquals(1L, proposals.voteEpoch(), "the update's epoch field is the epoch it votes in");
    assertEquals(
        GENESIS_MAX_BLOCK_BODY_SIZE,
        servedMaxBlockBodySize(replay(/* bootstrapEpoch */ 0L)),
        "baseline: the genesis-derived seed carries the Shelley-genesis maxBlockBodySize");

    // The block votes in epoch 1, so UPEC adopts it at the end of epoch 1 ⇒ in force from epoch 2.
    assertEquals(
        PROPOSED_MAX_BLOCK_BODY_SIZE,
        servedMaxBlockBodySizeEnteringEpoch(2L, block),
        "a main-window update is adopted at the end of the epoch it votes in");
  }

  // ── the self-contained seed: a late-window update must NOT be adopted an epoch early ───────────

  @Test
  void lateWindowUpdateIsNotInForceOneEpochEarly() throws IOException {
    // Submitted in epoch 1 within 2*stabilityWindow of the boundary ⇒ its epoch field is 2
    // (upstream VoteForNextEpoch), it waits in `futureProposals`, and UPEC tallies it at the END of
    // epoch 2 — so it is in force from epoch 3, not epoch 2.
    byte[] block = rewriteUpdate(MAX_BLOCK_BODY_90112, /* votes in epoch */ 2);
    assertEquals(2L, updateOf(block).voteEpoch(), "fixture: a late-window (next-epoch) proposal");

    assertEquals(
        GENESIS_MAX_BLOCK_BODY_SIZE,
        servedMaxBlockBodySizeEnteringEpoch(2L, block),
        "a late-window update is NOT in force in the epoch it votes in");
    assertEquals(
        PROPOSED_MAX_BLOCK_BODY_SIZE,
        servedMaxBlockBodySizeEnteringEpoch(3L, block),
        "it is in force from the epoch after it votes (and is not simply discarded)");
  }

  // ── the per-epoch phase-2 cost model: a cost-model PPU must not activate mid-epoch ─────────────

  @Test
  void costModelUpdateIsNotActiveInTheEpochItVotesIn() throws IOException {
    long[] proposedV1 = flatV1(205_665);
    byte[] proposingBlock = rewriteUpdate(costModelsPpUpdate(proposedV1), /* votes in epoch */ 1);
    byte[] plainBlock = fixture("preview-alonzo-block-txs.cbor"); // carries no `update`

    ChainDerivedCostModels fold =
        ChainDerivedCostModels.fromGenesis(
            resource("/genesis/preview-shelley-genesis.json"),
            resource("/genesis/preview-byron-genesis.json"),
            ALONZO_GENESIS,
            CONWAY_GENESIS,
            "preview",
            /* conwayProtocolMajor */ 9L,
            /* conwaySnapshotPParams */ null);

    long laterInEpoch1 = UPDATE_BLOCK_SLOT + 100; // the next block the soak phase-2-evaluates
    long inEpoch2 = PREVIEW.firstSlotOf(2) + 10;
    assertEquals(1L, PREVIEW.epochOf(laterInEpoch1), "fixture: still the proposing epoch");

    fold.applyBlock(new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), proposingBlock);
    fold.applyBlock(new LedgerPoint(laterInEpoch1, new byte[32]), plainBlock);

    assertTrue(
        fold.forSlot(laterInEpoch1).costModels().forLanguage(CostModels.PLUTUS_V1).isEmpty(),
        "a cost-model PPU is not enacted mid-epoch: the rest of the proposing epoch is still"
            + " phase-2'd under the model in force before it");

    fold.applyBlock(new LedgerPoint(inEpoch2, new byte[32]), plainBlock);
    assertArrayEquals(
        proposedV1,
        fold.forSlot(inEpoch2).costModels().forLanguage(CostModels.PLUTUS_V1).orElseThrow(),
        "the quorum winner is in force from the boundary after the epoch it votes in");
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  /**
   * The served {@code maxBlockBodySize} after the replay folds {@code updateBlock} (at its real
   * slot, in epoch 1) and then crosses into {@code epoch}. The self-contained seed is finalized —
   * folding in the adopted pre-Conway updates — at the first recurring-enactment boundary, so the
   * bootstrap epoch is set to {@code epoch - 1} to make {@code epoch} exactly that boundary: the
   * returned value is the served surface for {@code epoch}.
   */
  // ── BEAN-AR-20260818-30: a pending pre-Conway update is DROPPED at the hard fork ──────────────

  @Test
  void aStillPendingUpdateIsDroppedAtTheConwayHardFork() throws IOException {
    // BEAN-AR2-20260818-11 re-fixtured. This case previously used a MAIN-WINDOW update whose effect
    // epoch was the fork epoch itself, and asserted it was dropped. That is the wrong bucket: an
    // update effective AT the fork is no longer a pending proposal by then, and upstream adopts it
    // (see theUpdateEffectiveAtTheForkItselfIsAdopted below). The genuinely dropped bucket is the
    // LATE-WINDOW one — still sitting in `futureProposals` when the era changes, and therefore lost
    // with the untranslated proposal maps.
    //
    // Votes in epoch 2 ⇒ tallied at the END of epoch 2 ⇒ effective epoch 3, while the fork epoch is
    // 2. So effect > conwayFirstEpoch: still a bare proposal at the fork, dropped.
    byte[] update = rewriteUpdate(MAX_BLOCK_BODY_90112, /* votes in epoch */ 2); // effect: epoch 3
    assertEquals(2L, updateOf(update).voteEpoch(), "fixture: a late-window (next-epoch) proposal");

    GenesisStakingReplay replay = replay(/* bootstrapEpoch */ 1L);
    replay.applyBlock(new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), update);
    // The hard fork: the first CONWAY-ERA block, folded inside epoch 2. The era comes from the block
    // itself, which is what makes this independent of the operator's arming choice — gating on
    // firstRatifyEpoch instead discarded the legitimately in-force update in the tests above.
    replay.applyBlock(
        new LedgerPoint(PREVIEW.firstSlotOf(2L), new byte[32]), fixture("preview-conway-block.cbor"));
    replay.advanceEpochTo(PREVIEW.firstSlotOf(3L));

    assertEquals(
        GENESIS_MAX_BLOCK_BODY_SIZE,
        servedMaxBlockBodySize(replay),
        "a pre-Conway update still pending at the hard fork must be dropped, not enacted — the"
            + " chain never enacted it");
  }

  @Test
  void theUpdateEffectiveAtTheForkItselfIsAdopted() throws IOException {
    // The bucket the gate used to swallow. A main-window pre-Conway update is materialised into
    // `futurePParams` at SUBMISSION (Shelley/Rules/Ppup.hs:190-191) and solidified two stability
    // windows before the epoch ends (Shelley/Rules/Tick.hs solidifyNextEpochPParams), so by the fork
    // it is a decided outcome rather than a proposal. translateGovState carries that field across
    // explicitly — `& cgsFuturePParamsL .~ futurePParams` (Conway/Translation.hs:172) — and Conway's
    // first boundary adopts it via `& cgsCurPParamsL .~ nextEpochPParams govState0`
    // (Conway/Rules/Epoch.hs:323), which reads `knownFuturePParams` off that same carried field.
    //
    // This is not an edge case: it is the mechanism by which the fork's own protocol-version update
    // takes effect, so a node that drops it disagrees with the chain about every parameter the fork
    // was supposed to change.
    byte[] update = rewriteUpdate(MAX_BLOCK_BODY_90112, /* votes in epoch */ 1); // effect: epoch 2

    GenesisStakingReplay replay = replay(/* bootstrapEpoch */ 1L);
    replay.applyBlock(new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), update);
    replay.applyBlock(
        new LedgerPoint(PREVIEW.firstSlotOf(2L), new byte[32]), fixture("preview-conway-block.cbor"));
    replay.advanceEpochTo(PREVIEW.firstSlotOf(2L));

    assertEquals(
        PROPOSED_MAX_BLOCK_BODY_SIZE,
        servedMaxBlockBodySize(replay),
        "an update whose effect epoch IS the fork epoch was already decided before the era changed,"
            + " so it crosses in futurePParams and Conway's first boundary adopts it");
  }

  private static long servedMaxBlockBodySizeEnteringEpoch(long epoch, byte[] updateBlock)
      throws IOException {
    GenesisStakingReplay replay = replay(/* bootstrapEpoch */ epoch - 1);
    replay.applyBlock(new LedgerPoint(UPDATE_BLOCK_SLOT, new byte[32]), updateBlock);
    replay.advanceEpochTo(PREVIEW.firstSlotOf(epoch));
    return servedMaxBlockBodySize(replay);
  }

  private static long servedMaxBlockBodySize(GenesisStakingReplay replay) {
    return PParamsScalars.decode(replay.currentPParams()).scalars().get("maxBlockBodySize");
  }

  private static GenesisStakingReplay replay(long bootstrapEpoch) throws IOException {
    GenesisStakingReplay replay =
        new GenesisStakingReplay(new LedgerState(), new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    replay.enableSelfContainedRatify(
        ShelleyGenesis.parse(resource("/genesis/preview-shelley-genesis.json")),
        ALONZO_GENESIS,
        CONWAY_GENESIS,
        bootstrapEpoch,
        /* conwayProtocolMajor */ 9L);
    return replay;
  }

  /**
   * Rewrite the fixture's {@code update} field: every one of the seven genesis keys' verbatim
   * {@code protocol_param_update} becomes {@code ppupdate}, and the update's trailing {@code epoch}
   * field (which follows the seventh proposal) becomes {@code voteEpoch}. Nothing else changes —
   * CBOR maps/arrays are count-prefixed, not byte-length-prefixed, so replacing a value in place
   * needs no other edit, and the replay path never re-checks the block's body hash. Fails loudly if
   * the fixture stops matching, so the surgery can never silently no-op.
   */
  private static byte[] rewriteUpdate(byte[] ppupdate, int voteEpoch) throws IOException {
    byte[] raw = fixture("preview-alonzo-block-update.cbor");
    ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
    int replaced = 0;
    int epochAt = -1;
    int i = 0;
    while (i < raw.length) {
      if (i + REAL_D_PPUPDATE.length <= raw.length
          && Arrays.equals(
              raw,
              i,
              i + REAL_D_PPUPDATE.length,
              REAL_D_PPUPDATE,
              0,
              REAL_D_PPUPDATE.length)) {
        out.writeBytes(ppupdate);
        i += REAL_D_PPUPDATE.length;
        replaced++;
        epochAt = out.size(); // the `epoch` field follows the LAST (seventh) proposal
      } else {
        out.write(raw[i++]);
      }
    }
    assertEquals(7, replaced, "fixture: all seven genesis-key ppupdates rewritten");
    byte[] block = out.toByteArray();
    assertEquals(1, block[epochAt], "fixture: the on-chain update votes in epoch 1");
    block[epochAt] = (byte) voteEpoch; // 1 or 2 — a single CBOR uint byte
    return block;
  }

  /** The {@code update} field of the block's first transaction. */
  private static PreConwayPParamUpdate.Proposals updateOf(byte[] block) {
    return PreConwayPParamUpdate.decode(
            ConwayTx.rawItems(SegwitBlock.decode(block).segments().get(0)).get(0))
        .orElseThrow(() -> new IllegalStateException("fixture: no update field"));
  }

  /** A {@code protocol_param_update} carrying only {@code 18: cost_models} (a V1 vector). */
  private static byte[] costModelsPpUpdate(long[] v1) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(18)
        .writeEncoded(new CostModels(Map.of(CostModels.PLUTUS_V1, v1)).encodeCbor())
        .toByteArray();
  }

  /** A PlutusV1 cost vector (166 params per Alonzo) with every parameter set to {@code v}. */
  private static long[] flatV1(long v) {
    long[] a = new long[166];
    Arrays.fill(a, v);
    return a;
  }

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in =
        Regression_amed09_preconway_ppu_adoption_boundary.class.getResourceAsStream(
            "/block/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture /block/" + name);
      }
      return in.readAllBytes();
    }
  }

  private static String resource(String path) throws IOException {
    try (InputStream in =
        Regression_amed09_preconway_ppu_adoption_boundary.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + path);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
