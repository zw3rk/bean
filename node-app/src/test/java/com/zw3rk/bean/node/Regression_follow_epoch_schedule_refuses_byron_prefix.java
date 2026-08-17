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
 * <b>BEAN-ADR-20260817-18 — a from-genesis boot must be refused on a Byron-era network.</b>
 *
 * <p>{@link FullNodeMain#followEpochSchedule} keys off the boot mode: a from-genesis seed plus a
 * loaded genesis takes {@link EpochSchedule#fromGenesis}, which yields {@code (n, 0, 0, n)} — no
 * Byron prefix. Mainnet's real schedule is {@code (21_600, 4_492_800, 208, 432_000)} and preprod's is
 * {@code (21_600, 86_400, 4, 432_000)}. Nothing in {@code NodeConfig} rejects {@code --network
 * preprod --shelley-genesis … --producer --peers …} with no {@code --snapshot}, so the branch was
 * reachable from the command line; the schedule it hands every {@code PeerHeaderValidator} then puts
 * every epoch boundary in the wrong place, η never rolls at a real one, and every followed header
 * fails VRF.
 *
 * <p>The fix fails CLOSED rather than sending the follow path to the per-magic table. The
 * from-genesis "no Byron prefix" assumption is made identically by {@code FromGenesisEpochNonce}, the
 * leadership emitter's {@code scheduleEpochs}, and {@code ProducerWiring}'s {@code forgeEpochs},
 * under the same guard — so flipping only this branch would put the follow validators on a different
 * schedule from the chain the producer forges, which is the follow/forge skew {@code 8a19231de}
 * removed. Refusing the boot keeps them in agreement.
 *
 * <p>Companion to {@code Regression_follow_epoch_schedule_from_shelley_genesis}, which pins the
 * no-Byron-prefix (leios) cases this must not disturb.
 */
final class Regression_follow_epoch_schedule_refuses_byron_prefix {

  /** Mainnet's first Shelley slot — {@code fromGenesis(432000)} calls it epoch 10, not 208. */
  private static final long MAINNET_FIRST_SHELLEY_SLOT = 4_492_800L;

  /** Preprod's first Shelley slot — {@code fromGenesis(432000)} calls it epoch 0, not 4. */
  private static final long PREPROD_FIRST_SHELLEY_SLOT = 86_400L;

  private static final long SHELLEY_EPOCH_LENGTH = 432_000L;

  /**
   * (−) A from-genesis boot on preprod must be refused. Red before the fix: the seam happily
   * returned {@code fromGenesis(432000)}, under which preprod slot 86400 is epoch 0 instead of 4.
   */
  @Test
  void aFromGenesisFollowOnPreprodIsRefused() {
    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                FullNodeMain.followEpochSchedule(
                    true, genesisWithEpochLength(SHELLEY_EPOCH_LENGTH), "preprod"),
            "preprod's 4-epoch Byron prefix has no from-genesis equivalent, so the boot must fail"
                + " rather than hand the follow validators a schedule that never rolls η");

    assertTrue(
        thrown.getMessage().contains("Byron prefix"),
        "the error names the reason: " + thrown.getMessage());
    assertEquals(
        4L,
        EpochSchedule.forNetwork("preprod").epochOf(PREPROD_FIRST_SHELLEY_SLOT),
        "…the schedule the refusal protects: preprod slot 86400 is epoch 4");
    assertEquals(
        0L,
        EpochSchedule.fromGenesis(SHELLEY_EPOCH_LENGTH).epochOf(PREPROD_FIRST_SHELLEY_SLOT),
        "…and the one it used to return calls the same slot epoch 0");
  }

  /** (−) The same on mainnet, where the skew is 208 epochs wide. */
  @Test
  void aFromGenesisFollowOnMainnetIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () ->
            FullNodeMain.followEpochSchedule(
                true, genesisWithEpochLength(SHELLEY_EPOCH_LENGTH), "mainnet"),
        "mainnet's 208-epoch Byron prefix has no from-genesis equivalent");
    assertEquals(
        208L,
        EpochSchedule.forNetwork("mainnet").epochOf(MAINNET_FIRST_SHELLEY_SLOT),
        "mainnet slot 4492800 is epoch 208");
    assertEquals(
        10L,
        EpochSchedule.fromGenesis(SHELLEY_EPOCH_LENGTH).epochOf(MAINNET_FIRST_SHELLEY_SLOT),
        "…where the from-genesis schedule called it epoch 10");
  }

  /**
   * (+) The legitimate from-genesis nets are untouched: {@code leios} and {@code preview} start in a
   * Praos era at slot 0, so the genesis-derived schedule is exactly right and must still be used.
   */
  @Test
  void aFromGenesisFollowOnAPraosFromGenesisNetStillUsesTheGenesis() {
    assertEquals(
        EpochSchedule.fromGenesis(21_600L),
        FullNodeMain.followEpochSchedule(true, genesisWithEpochLength(21_600L), "leios"),
        "the respun magic-164 net's own epochLength — the case 8a19231de fixed");
    assertEquals(
        EpochSchedule.fromGenesis(86_400L),
        FullNodeMain.followEpochSchedule(true, genesisWithEpochLength(86_400L), "preview"),
        "preview has no Byron prefix either, so a from-genesis boot on it stays legal");
  }

  /**
   * (+) A snapshot-seeded boot on a Byron-era network is untouched — it never took the from-genesis
   * branch, and it must keep its per-magic anchor even with a genesis loaded.
   */
  @Test
  void aSnapshotSeededByronNetworkFollowIsUnaffected() {
    assertEquals(
        EpochSchedule.forNetwork("preprod"),
        FullNodeMain.followEpochSchedule(
            false, genesisWithEpochLength(SHELLEY_EPOCH_LENGTH), "preprod"),
        "no from-genesis seed ⇒ the per-magic anchor, exactly as before");
    assertEquals(
        EpochSchedule.forNetwork("mainnet"),
        FullNodeMain.followEpochSchedule(false, Optional.empty(), "mainnet"),
        "…and neither seed nor genesis is likewise unchanged");
  }

  /**
   * (+) An unrecognised network name has no per-magic anchor to contradict the genesis, so the guard
   * must not turn it into a new crash: a {@code create-testnet-data} devnet keeps working.
   */
  @Test
  void anUnnamedDevnetKeepsItsGenesisDerivedSchedule() {
    assertEquals(
        EpochSchedule.fromGenesis(1_000L),
        FullNodeMain.followEpochSchedule(true, genesisWithEpochLength(1_000L), "devnet-42"),
        "an unnamed net has nothing to check against, so the genesis stays authoritative");
  }

  /** A magic-164-shaped shelley-genesis carrying the given {@code epochLength}. */
  private static Optional<ShelleyGenesis> genesisWithEpochLength(long epochLength) {
    Ratio zero = new Ratio(BigInteger.ZERO, BigInteger.ONE);
    return Optional.of(
        new ShelleyGenesis(
            164L,
            "Testnet",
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
}
