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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * N28: the reward tick of {@link GenesisStakingReplay} computes each epoch's reward update under
 * the reward parameters the chain had in force, not under the Shelley genesis values for ever.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3} (the cited lines are the same text in {@code
 * cardano-ledger-conway-1.22.1.0}, which the relays run, at the lines given second):
 *
 * <ul>
 *   <li>The reward update reads the <em>previous</em> protocol parameters: {@code pr = es ^.
 *       prevPParamsEpochStateL}, {@code d = unboundRational (pr ^. ppDG)}, {@code eta | d >= 0.8 =
 *       1 | otherwise = blocksMade % expectedBlocks} with {@code expectedBlocks = floor ((1 - d) *
 *       f * slotsPerEpoch)} ({@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:120-138}; the
 *       same file in both trees), and a pool's apparent performance is 1 while {@code d >= 0.8}
 *       ({@code Shelley/Rewards.hs:92-95}, called at {@code :363}; both trees).
 *   <li>At a boundary the parameters of the epoch that ends become the previous ones and the
 *       adopted update the current ones: {@code & prevPParamsEpochStateL .~ pp &
 *       curPParamsEpochStateL .~ pp'} ({@code Shelley/Rules/Epoch.hs:182-183}; {@code :183-184}).
 *       So the update applied at the boundary out of epoch {@code e} rewards the blocks of epoch
 *       {@code e - 1} under the parameters of epoch {@code e - 1}.
 *   <li>A pre-Conway update sets {@code nOpt}, {@code a0}, {@code rho}, {@code tau} and {@code d}
 *       under keys 8 to 12 ({@code Shelley/PParams.hs:426, :435, :444, :453, :462}; {@code :414,
 *       :422, :430, :438, :446}).
 *   <li>From Babbage on there is no {@code d}: {@code ppDG = to (const minBound)} ({@code
 *       eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:199}; {@code :198}), and the hard
 *       fork translates the previous parameters with the current ones ({@code
 *       Babbage/Translation.hs:161-162}; {@code :158-159}), so every reward update computed in a
 *       Babbage or later epoch has {@code d = 0}, whatever the last Alonzo value was.
 * </ul>
 *
 * <p>Before the fix the replay seeded the reward parameters once, from the Shelley genesis ({@code
 * d = 1} on Preview), and never changed them: every later boundary took the {@code d >= 0.8}
 * branch, drew the full {@code rho} expansion from the reserves and rated every pool at apparent
 * performance 1.
 *
 * <p><b>Fixtures.</b> {@code preview-alonzo-block-update.cbor} is the real Preview block at slot
 * 86600 (epoch 1) in which all seven genesis delegates propose {@code {12: 0/1}}, {@code d = 0},
 * voting in epoch 1; the genesis quorum is 5. {@code preview-conway-block.cbor} is a Conway block
 * whose transaction-bodies segment is empty. The pots are hand-built: no pool is registered and no
 * stake is delegated, so nothing is paid out and each boundary moves exactly the treasury cut of
 * the pot, {@code floor(tau * (floor(min(1, eta) * rho * reserves) + fees))}, from the reserves to
 * the treasury.
 */
final class Regression_n28_reward_tick_follows_the_chains_reward_params {

  private static final EpochSchedule PREVIEW = EpochSchedule.forNetwork("preview");

  /** The update fixture's real slot: Preview epoch 1 (86400 .. 172799). */
  private static final long UPDATE_BLOCK_SLOT = 86_600L;

  /** The fixture's {@code protocol_param_update}, seven identical copies: {@code {12: 0/1}}. */
  private static final byte[] D_ZERO = HexFormat.of().parseHex("a10cd81e820001");

  /** {@code {12: 1/2}}: the same length, a different value. */
  private static final byte[] D_ONE_HALF = HexFormat.of().parseHex("a10cd81e820102");

  /** {@code {8: 500}}: {@code nOpt}. */
  private static final byte[] N_OPT_500 = HexFormat.of().parseHex("a1081901f4");

  private static final long RESERVES = 30_000_000_000_000_000L;

  // Preview's Shelley genesis: rho 3/1000, tau 1/5, f 1/20, 86400 slots, so 4320 expected blocks.
  private static final long RHO_DENOMINATOR = 1000L;
  private static final long RHO_NUMERATOR = 3L;
  private static final long TAU_DENOMINATOR = 5L;
  private static final long EXPECTED_BLOCKS = 4320L;

  private static final String ALONZO_GENESIS =
      "{ \"maxValueSize\": 5000, \"collateralPercentage\": 150, \"maxCollateralInputs\": 3 }";
  private static final String CONWAY_GENESIS =
      "{ \"committeeMinSize\": 7, \"committeeMaxTermLength\": 146, \"govActionLifetime\": 6,"
          + " \"govActionDeposit\": 100000000000, \"dRepDeposit\": 500000000, \"dRepActivity\": 20,"
          + " \"plutusV3CostModel\": [1, 2, 3] }";

  // ---- the chain lowers d: the update reaches the reward tick --------------------------------

  @Test
  void anEpochAfterTheChainSetDToZeroIsRewardedByItsBlocks() throws IOException {
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = replayFollowingUpdates(ledger);
    // Epoch 1: the seven delegates propose d = 0. UPEC adopts it at the end of epoch 1, so it is
    // the d of epoch 2.
    replay.applyBlock(point(UPDATE_BLOCK_SLOT), fixture("preview-alonzo-block-update.cbor"));
    replay.advanceEpochTo(PREVIEW.firstSlotOf(3));
    Pots enteringEpoch3 = pots(ledger);

    // The boundary out of epoch 3 rewards the blocks of epoch 2 under the parameters of epoch 2:
    // d = 0 and no block was made, so eta = 0, nothing is drawn from the reserves, and epoch 2
    // accrued no fee.
    replay.advanceEpochTo(PREVIEW.firstSlotOf(4));
    Pots enteringEpoch4 = pots(ledger);

    assertEquals(
        enteringEpoch3.treasury(),
        enteringEpoch4.treasury(),
        "d = 0 in epoch 2 and no block made in it: eta = 0 / 4320, so no treasury cut. Under the"
            + " genesis d = 1 the cut of a full expansion lands here");
    assertEquals(
        enteringEpoch3.reserves(),
        enteringEpoch4.reserves(),
        "d = 0 in epoch 2 and no block made in it: no monetary expansion leaves the reserves");
  }

  @Test
  void theEpochTheUpdateVotesInIsStillRewardedUnderTheOldD() throws IOException {
    // The update is in force from epoch 2. The boundary out of epoch 2 rewards epoch 1, whose d
    // was still the genesis 1: eta = 1, the full expansion, with the fees the update transaction
    // paid in epoch 1.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = replayFollowingUpdates(ledger);
    replay.applyBlock(point(UPDATE_BLOCK_SLOT), fixture("preview-alonzo-block-update.cbor"));
    replay.advanceEpochTo(PREVIEW.firstSlotOf(2));
    Pots enteringEpoch2 = pots(ledger);
    assertTrue(enteringEpoch2.fees() > 0, "fixture: the update transaction paid a fee in epoch 1");

    replay.advanceEpochTo(PREVIEW.firstSlotOf(3));
    Pots enteringEpoch3 = pots(ledger);

    long cut = treasuryCut(fullExpansion(enteringEpoch2.reserves()) + enteringEpoch2.fees());
    assertEquals(
        enteringEpoch2.treasury() + cut,
        enteringEpoch3.treasury(),
        "epoch 1 is rewarded under d = 1: the adopted d = 0 is not applied one boundary early");
    assertEquals(0L, enteringEpoch3.fees(), "the fees of epoch 1 went into that pot");
  }

  @Test
  void anAdoptedNOptIsInForceFromTheEpochAfterItVotes() throws IOException {
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = replayFollowingUpdates(ledger);
    replay.applyBlock(point(UPDATE_BLOCK_SLOT), rewriteUpdate(N_OPT_500, 7));
    RewardParams genesis = rewardParams(ledger);
    assertEquals(150L, genesis.nOpt(), "fixture: Preview's genesis nOpt");

    // Adopted at the end of epoch 1: the parameters of epoch 2. The boundary out of epoch 2 still
    // rewards epoch 1, under 150.
    replay.advanceEpochTo(PREVIEW.firstSlotOf(2));
    assertEquals(150L, rewardParams(ledger).nOpt(), "epoch 1 is rewarded under the old nOpt");
    assertEquals(
        Map.of(2L, new RewardParams(genesis.rho(), genesis.tau(), genesis.a0(), 500L, genesis.d())),
        ledger.snapshot().stagedRewardParams(),
        "nOpt 500 is staged for epoch 2 on, the other four as they were");

    // The boundary out of epoch 3 rewards epoch 2: 500.
    replay.advanceEpochTo(PREVIEW.firstSlotOf(3));
    assertEquals(
        new RewardParams(genesis.rho(), genesis.tau(), genesis.a0(), 500L, genesis.d()),
        rewardParams(ledger),
        "epoch 2 is rewarded under the adopted nOpt");
    assertTrue(ledger.snapshot().stagedRewardParams().isEmpty(), "nothing left staged");
  }

  // ---- Babbage has no d ----------------------------------------------------------------------

  @Test
  void aBabbageOrLaterEpochIsRewardedUnderDZeroWhateverTheGenesisSays() throws IOException {
    // No update on this chain: the genesis d = 1 is never lowered by a proposal. The first block
    // of a Babbage or later era is in epoch 2.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = replayWithoutUpdates(ledger);
    replay.applyBlock(point(PREVIEW.firstSlotOf(2)), fixture("preview-conway-block.cbor"));
    Pots enteringEpoch2 = pots(ledger);
    // The boundaries out of epochs 0 and 1 ran under the genesis d = 1, the second of them being
    // the hard fork's own: its update was computed in the last epoch of the old era.
    assertEquals(
        twoFullExpansions().treasury(),
        enteringEpoch2.treasury(),
        "the boundary of the hard fork applies the update of the old era, under its d");
    assertEquals(0L, enteringEpoch2.fees(), "fixture: the block carries no transaction");

    // Out of epoch 2, a Babbage or later epoch: d = 0. It rewards epoch 1, which made no block.
    replay.advanceEpochTo(PREVIEW.firstSlotOf(3));
    Pots enteringEpoch3 = pots(ledger);
    assertEquals(
        enteringEpoch2.treasury(),
        enteringEpoch3.treasury(),
        "ppDG is the constant 0 from Babbage on: no block in epoch 1, so eta = 0 and no cut");
    assertEquals(enteringEpoch2.reserves(), enteringEpoch3.reserves(), "and no expansion");

    // Out of epoch 3: it rewards epoch 2, in which the one fixture block was made: eta = 1/4320.
    replay.advanceEpochTo(PREVIEW.firstSlotOf(4));
    Pots enteringEpoch4 = pots(ledger);
    long blockProportional =
        enteringEpoch3.reserves() * RHO_NUMERATOR / (RHO_DENOMINATOR * EXPECTED_BLOCKS);
    assertEquals(
        enteringEpoch3.treasury() + treasuryCut(blockProportional),
        enteringEpoch4.treasury(),
        "one block of the 4320 expected: the expansion is block-proportional, not the full rho");
  }

  // ---- the valid neighbours: a d the chain did not lower stays ------------------------------

  @Test
  void aChainThatNeverLowersDKeepsTheGenesisD() {
    // No block at all: no update, no Babbage block. Every boundary runs under the genesis d = 1,
    // eta = 1, as before.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = replayWithoutUpdates(ledger);
    replay.advanceEpochTo(PREVIEW.firstSlotOf(2));
    assertEquals(twoFullExpansions(), pots(ledger), "two boundaries, each the full expansion");
    // The first of them by hand: floor(3/1000 * 3e16) = 9e13 drawn, floor(1/5 * 9e13) = 1.8e13
    // kept by the treasury, the rest back to the reserves.
    assertEquals(
        new Pots(18_000_000_000_000L, RESERVES - 18_000_000_000_000L, 0L),
        afterFullExpansion(new Pots(0L, RESERVES, 0L)),
        "the arithmetic of one full expansion");
  }

  @Test
  void aProposalBelowTheGenesisQuorumDoesNotLowerD() throws IOException {
    // Four delegates propose d = 0 and three d = 1/2: no value has the quorum of 5, so the update
    // is not adopted and epoch 2 is still rewarded under the genesis d = 1.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = replayFollowingUpdates(ledger);
    replay.applyBlock(point(UPDATE_BLOCK_SLOT), rewriteUpdate(D_ONE_HALF, 3));
    replay.advanceEpochTo(PREVIEW.firstSlotOf(3));
    Pots enteringEpoch3 = pots(ledger);

    replay.advanceEpochTo(PREVIEW.firstSlotOf(4));

    assertEquals(
        enteringEpoch3.treasury() + treasuryCut(fullExpansion(enteringEpoch3.reserves())),
        pots(ledger).treasury(),
        "an update the genesis quorum did not adopt changes nothing: d = 1, the full expansion");
  }

  // ---- who tallies the proposals: the replay needs the genesis quorum ------------------------

  @Test
  void aRewardOnlyReplayGivenTheGenesisFollowsTheUpdate() throws IOException {
    // No self-contained seed: enableRewards(genesis, pots) carries the quorum itself, which is how
    // GenesisStakingReplayMain arms the reward tick in every one of its modes.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay =
        new GenesisStakingReplay(ledger, new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    replay.enableRewards(previewGenesis(), new Pots(0L, RESERVES, 0L));
    replay.applyBlock(point(UPDATE_BLOCK_SLOT), fixture("preview-alonzo-block-update.cbor"));
    replay.advanceEpochTo(PREVIEW.firstSlotOf(3));
    Pots enteringEpoch3 = pots(ledger);

    replay.advanceEpochTo(PREVIEW.firstSlotOf(4));

    assertEquals(
        enteringEpoch3,
        pots(ledger),
        "d = 0 in epoch 2 and no block made in it: the boundary out of epoch 3 moves nothing");
  }

  @Test
  void withoutAGenesisQuorumNoProposalIsAdopted() throws IOException {
    // The five-argument form and no seed: the replay was never told the quorum. It must not tally
    // the proposals against a quorum of zero, under which any single proposal would win. d stays
    // the seeded 1 (until Babbage), as it did before.
    LedgerState ledger = new LedgerState();
    GenesisStakingReplay replay = replayWithoutUpdates(ledger);
    replay.applyBlock(point(UPDATE_BLOCK_SLOT), fixture("preview-alonzo-block-update.cbor"));
    replay.advanceEpochTo(PREVIEW.firstSlotOf(3));
    Pots enteringEpoch3 = pots(ledger);

    replay.advanceEpochTo(PREVIEW.firstSlotOf(4));

    assertEquals(
        enteringEpoch3.treasury() + treasuryCut(fullExpansion(enteringEpoch3.reserves())),
        pots(ledger).treasury(),
        "no quorum known, nothing adopted: the seeded d = 1 and its full expansion");
  }

  // ---- the reward parameters of a protocol_param_update --------------------------------------

  @Test
  void theRewardParametersOfAnUpdateAreItsKeys8To12() {
    // {8: 500, 9: 30([3, 10]), 10: 30([3, 1000]), 11: 30([1, 5]), 12: 30([1, 2])}
    byte[] update =
        HexFormat.of()
            .parseHex(
                "a5"
                    + "081901f4"
                    + "09d81e82030a"
                    + "0ad81e82031903e8"
                    + "0bd81e820105"
                    + "0cd81e820102");
    PreConwayPParamUpdate.RewardParamDelta delta = PreConwayPParamUpdate.rewardParamDelta(update);

    assertEquals(OptionalLong.of(500L), delta.nOpt(), "key 8, nOpt");
    assertEquals(Optional.of(Ratio.of(3, 10)), delta.a0(), "key 9, a0");
    assertEquals(Optional.of(Ratio.of(3, 1000)), delta.rho(), "key 10, rho");
    assertEquals(Optional.of(Ratio.of(1, 5)), delta.tau(), "key 11, tau");
    assertEquals(Optional.of(Ratio.of(1, 2)), delta.decentralisation(), "key 12, d");
    assertEquals(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 500L, Ratio.of(1, 2)),
        delta.overlay(new RewardParams(Ratio.of(1, 100), Ratio.of(1, 10), Ratio.ZERO, 150L)),
        "every value the update sets replaces the base's");
  }

  @Test
  void theRealPreviewUpdateSetsDAndNothingElse() {
    PreConwayPParamUpdate.RewardParamDelta delta = PreConwayPParamUpdate.rewardParamDelta(D_ZERO);

    assertEquals(Optional.of(Ratio.ZERO), delta.decentralisation(), "{12: 0/1}");
    RewardParams base =
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150L, Ratio.ONE);
    assertEquals(
        new RewardParams(base.rho(), base.tau(), base.a0(), base.nOpt(), Ratio.ZERO),
        delta.overlay(base),
        "only d changes");
  }

  @Test
  void anUpdateOfOtherParametersHasNoRewardParameters() {
    // {2: 90112}, maxBlockBodySize
    PreConwayPParamUpdate.RewardParamDelta delta =
        PreConwayPParamUpdate.rewardParamDelta(HexFormat.of().parseHex("a1021a00016000"));

    assertTrue(delta.isEmpty(), "keys 8 to 12 are all absent");
    RewardParams base =
        new RewardParams(Ratio.of(3, 1000), Ratio.of(1, 5), Ratio.of(3, 10), 150L, Ratio.ONE);
    assertEquals(base, delta.overlay(base), "an empty delta is the identity");
  }

  // ---- harness -------------------------------------------------------------------------------

  /**
   * A replay with the reward tick on and the pre-Conway update fold armed, as {@code
   * Phase2CostModelTracker} arms it: the self-contained seed knows the genesis quorum. Enactment is
   * armed far ahead (epoch 101), so no boundary of these tests runs RATIFY.
   */
  private static GenesisStakingReplay replayFollowingUpdates(LedgerState ledger)
      throws IOException {
    GenesisStakingReplay replay = replayWithoutUpdates(ledger);
    replay.enableSelfContainedRatify(
        previewGenesis(), ALONZO_GENESIS, CONWAY_GENESIS, /* bootstrapEpoch */ 100L, 9L);
    return replay;
  }

  /** A replay with the reward tick on, seeded from Preview's Shelley genesis ({@code d = 1}). */
  private static GenesisStakingReplay replayWithoutUpdates(LedgerState ledger) {
    ShelleyGenesis shelley = previewGenesis();
    assertEquals(Ratio.ONE, shelley.rewardParams().d(), "fixture: Preview's genesis d is 1");
    assertEquals(5L, shelley.updateQuorum(), "fixture: Preview's genesis quorum");
    GenesisStakingReplay replay =
        new GenesisStakingReplay(ledger, new GovernanceTracker(), PREVIEW);
    replay.seedGenesis();
    replay.enableRewards(
        shelley.slotCoeffInverse(),
        shelley.epochLength(),
        shelley.maxLovelaceSupply(),
        shelley.rewardParams(),
        new Pots(0L, RESERVES, 0L));
    return replay;
  }

  private static ShelleyGenesis previewGenesis() {
    try (InputStream in =
        Regression_n28_reward_tick_follows_the_chains_reward_params.class.getResourceAsStream(
            "/genesis/preview-shelley-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("missing fixture preview-shelley-genesis.json");
      }
      return ShelleyGenesis.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, new byte[32]);
  }

  private static Pots pots(LedgerState ledger) {
    return ledger.pots().orElseThrow();
  }

  private static RewardParams rewardParams(LedgerState ledger) {
    return ledger.snapshot().rewardParams().orElseThrow();
  }

  /** {@code floor(rho * reserves)}: the monetary expansion at {@code eta = 1}. */
  private static long fullExpansion(long reserves) {
    return reserves * RHO_NUMERATOR / RHO_DENOMINATOR;
  }

  /** {@code floor(tau * pot)}: what the treasury keeps of a reward pot. */
  private static long treasuryCut(long pot) {
    return pot / TAU_DENOMINATOR;
  }

  /** The pots after one boundary at {@code eta = 1} with nothing paid out and no fee. */
  private static Pots afterFullExpansion(Pots before) {
    long cut = treasuryCut(fullExpansion(before.reserves()));
    return new Pots(before.treasury() + cut, before.reserves() - cut, before.fees());
  }

  private static Pots twoFullExpansions() {
    return afterFullExpansion(afterFullExpansion(new Pots(0L, RESERVES, 0L)));
  }

  /**
   * The update fixture with the first {@code count} of its seven identical {@code
   * protocol_param_update} values replaced by {@code ppupdate}. Nothing else changes: maps and
   * arrays are count-prefixed, and the replay does not re-check the body hash. Fails if the fixture
   * stops matching.
   */
  private static byte[] rewriteUpdate(byte[] ppupdate, int count) throws IOException {
    byte[] raw = fixture("preview-alonzo-block-update.cbor");
    ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
    int seen = 0;
    int i = 0;
    while (i < raw.length) {
      if (i + D_ZERO.length <= raw.length
          && Arrays.equals(raw, i, i + D_ZERO.length, D_ZERO, 0, D_ZERO.length)) {
        out.writeBytes(seen < count ? ppupdate : D_ZERO);
        i += D_ZERO.length;
        seen++;
      } else {
        out.write(raw[i++]);
      }
    }
    assertEquals(7, seen, "fixture: seven genesis delegates propose {12: 0/1}");
    return out.toByteArray();
  }

  private static byte[] fixture(String name) throws IOException {
    try (InputStream in =
        Regression_n28_reward_tick_follows_the_chains_reward_params.class.getResourceAsStream(
            "/block/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture /block/" + name);
      }
      return in.readAllBytes();
    }
  }
}
