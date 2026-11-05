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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigInteger;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>The follow path's epoch schedule must come from the shelley-genesis on a snapshot-less net</b>
 * — the 2026-08-07 magic-164 respin regression.
 *
 * <p>{@code followMultiPeer} seeded its per-peer {@link PeerHeaderValidator}s with {@code
 * EpochSchedule.forNetwork(network)}, a fixed per-magic table whose {@code leios} entry hard-codes
 * {@code epochLength 86400}. The forge seed (ProducerWiring {@code forgeEpochs}) and the leadership
 * emitter ({@code scheduleEpochs}) already derived it from the loaded {@code shelley-genesis}; only
 * the follow did not. A {@code create-testnet-data} network re-spins with a new {@code
 * epochLength}, so the table entry goes stale the moment the net is re-created — the respin moved
 * it {@code 86400 → 21600}.
 *
 * <p>With the stale 86400 every epoch boundary lands in the wrong place and η is never rolled at
 * the real one. The live failure was exact and total: epoch 0 validated and adopted normally up to
 * slot 21599, then EVERY header from slot 21601 (the first slot of epoch 1) failed VRF —
 *
 * <pre>
 * [violation] type=HEADER_CRYPTO
 *     detail=header slot 21601 failed KES/VRF/op-cert crypto chain
 * </pre>
 *
 * <p>and the follow stalled at 21599 forever.
 *
 * <p>Pins {@link FullNodeMain#followEpochSchedule} — the pure seam the production call site uses —
 * across all four branches of its AND guard, and pins the consequence (where the epoch-1 boundary
 * actually falls), not merely the field.
 */
final class Regression_follow_epoch_schedule_from_shelley_genesis {

  /** The respun magic-164 devnet's epoch length. The stale table entry said 86400. */
  private static final long RESPUN_EPOCH_LENGTH = 21_600L;

  /**
   * The pre-respin length. {@code followEpochSchedule} must return it when the genesis declares it,
   * which is how this test shows the seam reads the file rather than a constant. The named {@code
   * "leios"} fallback is the current Musashi length, 21600, not this value.
   */
  private static final long PRE_RESPIN_EPOCH_LENGTH = 86_400L;

  /** The first slot of epoch 1 on the respun net — the slot every header was rejected at. */
  private static final long FIRST_SLOT_OF_EPOCH_1 = 21_601L;

  /** The last slot the live follow adopted before it wedged. */
  private static final long LAST_ADOPTED_SLOT = 21_599L;

  /** A magic-164-shaped shelley-genesis carrying the given {@code epochLength}. */
  private static Optional<ShelleyGenesis> genesisWithEpochLength(long epochLength) {
    return genesisWithMagicAndEpochLength(164L, "Testnet", epochLength);
  }

  /** The same shape with an explicit magic, for the public-magic refusal cases below. */
  private static Optional<ShelleyGenesis> genesisWithMagicAndEpochLength(
      long magic, String networkName, long epochLength) {
    Ratio zero = new Ratio(BigInteger.ZERO, BigInteger.ONE);
    return Optional.of(
        new ShelleyGenesis(
            magic,
            networkName,
            epochLength,
            1L,
            0.05,
            2_160L,
            129_600L,
            62L,
            5L,
            45_000_000_000_000_000L,
            "2026-08-07T00:00:00Z",
            10,
            0,
            0.0,
            zero,
            zero,
            zero,
            500L,
            Map.of(),
            Map.of()));
  }

  /**
   * The (−) case: from-genesis seed present and the genesis loaded, the schedule tracks the
   * genesis's {@code epochLength}. Red with {@code EpochSchedule.forNetwork(network)} — the {@code
   * leios} table entry answers 86400 for a net whose epochs are 21600 slots long.
   */
  @Test
  void aFromGenesisFollowTakesTheEpochLengthFromTheRespunGenesis() {
    EpochSchedule schedule =
        FullNodeMain.followEpochSchedule(
            true, genesisWithEpochLength(RESPUN_EPOCH_LENGTH), "leios");

    assertEquals(
        RESPUN_EPOCH_LENGTH,
        schedule.shelleyEpochLength(),
        "the follow validators' epoch length must be the respun genesis's 21600, not the stale"
            + " EpochSchedule.forNetwork(\"leios\") table entry");
    assertNotEquals(
        PRE_RESPIN_EPOCH_LENGTH,
        schedule.shelleyEpochLength(),
        "86400 is the pre-respin table value that stalled the live follow at slot 21599");
    assertEquals(
        EpochSchedule.fromGenesis(RESPUN_EPOCH_LENGTH),
        schedule,
        "…and the whole schedule is the from-genesis shape ProducerWiring's forgeEpochs and the"
            + " leadership emitter's scheduleEpochs already used — one source of truth");
  }

  /**
   * The same call with a different genesis {@code epochLength} must answer differently — proving
   * the seam reads the genesis rather than returning any constant (86400 happens to be the value
   * the stale table also returns, so a hard-coded implementation would pass the previous test's
   * negation only by coincidence).
   */
  @Test
  void theScheduleTracksTheGenesisRatherThanAConstant() {
    assertEquals(
        PRE_RESPIN_EPOCH_LENGTH,
        FullNodeMain.followEpochSchedule(
                true, genesisWithEpochLength(PRE_RESPIN_EPOCH_LENGTH), "leios")
            .shelleyEpochLength(),
        "a genesis declaring 86400 yields 86400 — the seam follows the genesis, not a constant");
    assertEquals(
        432_000L,
        FullNodeMain.followEpochSchedule(true, genesisWithEpochLength(432_000L), "leios")
            .shelleyEpochLength(),
        "…and a third, unrelated epoch length is carried through unchanged");
  }

  /**
   * The consequence the violated field actually caused: where the epoch-1 boundary falls. This is
   * the property whose breakage stalled the node — with the stale 86400 schedule slot 21601 is
   * still epoch 0, so η is never rolled and every header from there fails VRF.
   */
  @Test
  void theEpochOneBoundaryIsWhereTheGenesisPutsIt() {
    EpochSchedule schedule =
        FullNodeMain.followEpochSchedule(
            true, genesisWithEpochLength(RESPUN_EPOCH_LENGTH), "leios");

    assertEquals(
        0L,
        schedule.epochOf(LAST_ADOPTED_SLOT),
        "slot 21599 is the last slot of epoch 0 — the live follow adopted exactly this far");
    assertEquals(
        1L,
        schedule.epochOf(FIRST_SLOT_OF_EPOCH_1),
        "slot 21601 is in epoch 1, so η rolls at the boundary; the stale 86400 schedule still"
            + " called it epoch 0 and every header there failed KES/VRF/op-cert (HEADER_CRYPTO)");
    assertEquals(
        RESPUN_EPOCH_LENGTH, schedule.firstSlotOf(1L), "…and the boundary itself is at slot 21600");
  }

  /**
   * Named networks are NOT affected: without a from-genesis seed the seam resolves through {@link
   * EpochSchedule#forNetwork} unchanged, keeping preprod's Byron prefix (which {@code fromGenesis}
   * cannot express at all).
   */
  @Test
  void aNamedNetworkFollowKeepsItsPerMagicSchedule() {
    assertEquals(
        EpochSchedule.forNetwork("preprod"),
        FullNodeMain.followEpochSchedule(
            false, genesisWithEpochLength(RESPUN_EPOCH_LENGTH), "preprod"),
        "a snapshot-seeded preprod follow keeps the per-magic anchor even when a genesis is"
            + " loaded — its 4-epoch Byron prefix has no from-genesis equivalent");
    assertEquals(
        4L,
        FullNodeMain.followEpochSchedule(
                false, genesisWithEpochLength(RESPUN_EPOCH_LENGTH), "preprod")
            .epochOf(86_400L),
        "…so preprod slot 86400 is still the first Shelley slot of epoch 4");
  }

  /**
   * A custom (workbench) label with a loaded genesis and no snapshot seed must not crash: there
   * is no named anchor to contradict the genesis, so the schedule derives from it. The live
   * failure was {@code IllegalArgumentException("unknown network: devnet")} killing a seeded
   * follower at startup (exit 70) — the schedule the peerless boot already used.
   */
  @Test
  void anUnrecognisedLabelWithALoadedGenesisDerivesFromTheGenesis() {
    EpochSchedule schedule =
        FullNodeMain.followEpochSchedule(
            false, genesisWithEpochLength(RESPUN_EPOCH_LENGTH), "devnet");

    assertEquals(
        EpochSchedule.fromGenesis(RESPUN_EPOCH_LENGTH),
        schedule,
        "a devnet follower with a loaded genesis follows the genesis schedule, not the table");
    assertEquals(
        1L,
        schedule.epochOf(FIRST_SLOT_OF_EPOCH_1),
        "…so its epoch-1 boundary matches any producer on the same genesis");
  }

  /**
   * …but without a loaded genesis the unknown label still fails closed: nothing to derive from.
   */
  @Test
  void anUnrecognisedLabelWithoutAGenesisStillRefuses() {
    assertThrows(
        IllegalArgumentException.class,
        () -> FullNodeMain.followEpochSchedule(false, Optional.empty(), "devnet"),
        "no genesis to derive from ⇒ the unknown label still refuses");
  }

  /**
   * The guard is an AND, not an OR: a from-genesis seed with no loaded genesis has nothing to
   * derive from, so it must fall back to the table rather than dereference an empty Optional.
   */
  @Test
  void aSeedWithoutALoadedGenesisFallsBackToTheTable() {
    assertEquals(
        EpochSchedule.forNetwork("leios"),
        FullNodeMain.followEpochSchedule(true, Optional.empty(), "leios"),
        "seed present but genesis absent ⇒ forNetwork(network); the guard must not NPE or"
            + " dereference an empty Optional");
    assertEquals(
        EpochSchedule.forNetwork("preview"),
        FullNodeMain.followEpochSchedule(false, Optional.empty(), "preview"),
        "neither seed nor genesis ⇒ the unchanged per-magic schedule");
  }

  /**
   * A mistyped public label ("mainet") with the real mainnet genesis must refuse fail-closed
   * instead of deriving a schedule with no Byron prefix: an unknown label on a public magic is a
   * typo, never a workbench devnet (those use non-public magics). Both the from-genesis seed and
   * the unnamed-label fallback refuse — the live symptom went through the seed branch.
   */
  @Test
  void aTypoLabelOnAPublicMagicRefusesInsteadOfDeriving() {
    Optional<ShelleyGenesis> mainnetGenesis =
        genesisWithMagicAndEpochLength(764824073L, "Mainnet", 432_000L);
    for (boolean seed : new boolean[] {false, true}) {
      IllegalArgumentException thrown =
          assertThrows(
              IllegalArgumentException.class,
              () -> FullNodeMain.followEpochSchedule(seed, mainnetGenesis, "mainet"),
              "unknown label + public magic ⇒ refuse, never fromGenesis (seed=" + seed + ")");
      assertTrue(
          thrown.getMessage().contains("mainet"),
          "the refusal must name the offending label, got: " + thrown.getMessage());
    }
  }

  /**
   * A snapshot boot must refuse too: {@code bootEpochSchedule} takes the genesis clock for an
   * unknown label without consulting the schedule seam, so the typo would otherwise reach the
   * snapshot overlay on a Byron-prefix-less schedule.
   */
  @Test
  void aSnapshotBootOnATypoLabelAndPublicMagicRefuses() {
    Optional<ShelleyGenesis> mainnetGenesis =
        genesisWithMagicAndEpochLength(764824073L, "Mainnet", 432_000L);
    IllegalArgumentException thrown =
        assertThrows(
            IllegalArgumentException.class,
            () -> FullNodeMain.bootEpochSchedule(true, mainnetGenesis, "mainet"),
            "snapshot + unknown label + public magic ⇒ refuse before the overlay");
    assertTrue(
        thrown.getMessage().contains("mainet"),
        "the refusal must name the offending label, got: " + thrown.getMessage());
  }

  /**
   * Control: a custom label on a non-public magic still derives from the genesis on both paths —
   * the refusal above fires only on the typo-shaped combination.
   */
  @Test
  void aCustomLabelOnANonPublicMagicStillDerives() {
    Optional<ShelleyGenesis> devnetGenesis =
        genesisWithMagicAndEpochLength(42L, "Testnet", RESPUN_EPOCH_LENGTH);
    for (boolean seed : new boolean[] {false, true}) {
      assertEquals(
          EpochSchedule.fromGenesis(RESPUN_EPOCH_LENGTH),
          FullNodeMain.followEpochSchedule(seed, devnetGenesis, "devnet"),
          "devnet + magic 42 ⇒ the genesis schedule on either path (seed=" + seed + ")");
    }
  }
}
