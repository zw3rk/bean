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
package com.zw3rk.bean.diagnostics.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * <b>BEAN-ADR-20260817-06 — a genesis seed failure must fail the boot, not the tracker.</b>
 *
 * <p>{@code ShelleyGenesisInjection.parse} throws {@code IllegalArgumentException} on a genesis it
 * does not recognise — deliberately, so an unreadable genesis can never masquerade as an empty one.
 * The genesis branch of {@link SnapshotLedgerStateFactory#build} caught that, printed one line to
 * stderr, and returned {@code null}.
 *
 * <p>On a <b>cold</b> boot that was harmless: {@code StorageWiring} parses the genesis first to seed
 * the raw UTxO base and the process dies loudly. On a <b>warm</b> boot the cached raw-base generation
 * means {@code StorageWiring} never parses at all, so this catch was the only reader — and the
 * snapshot-less boot's mempool starts relaxed ({@code Regression_leios_from_genesis_mempool_armed}),
 * so {@code FullNodeMain.requireProducerValidationStateSource} does not fire on the null tracker
 * either. The node came up with no σ, was never elected, and reported it in a single stderr line:
 * precisely the silent state {@code 1319f3eb2} set out to abolish.
 */
final class Regression_genesis_seed_failure_fails_closed {

  private static final long EPOCH_LENGTH = 100L;
  private static final long SLOT_COEFF_INVERSE = 20L;
  private static final long MAX_SUPPLY = 45_000_000L;

  /** The undo-log depth (K-KPARAM); mainnet's k keeps these cases exactly as they were. */
  private static final int UNDO_DEPTH_K =
      com.zw3rk.bean.consensus.ConsensusConstants.MAINNET_SECURITY_PARAM_K;

  /**
   * (−) An operator who passed {@code --shelley-genesis} must be told loudly. Red before the fix:
   * {@code build} returned null and the caller carried on with no ledger-state tracker.
   */
  @Test
  void aGenesisSeedFailureThrowsInsteadOfReturningANullTracker() {
    IllegalArgumentException unreadable =
        new IllegalArgumentException("shelley genesis matches no known injection layout");

    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                SnapshotLedgerStateFactory.build(
                    null,
                    null,
                    "devnet",
                    false,
                    Optional.of(bootstrap(state -> { throw unreadable; })),
                    Optional.empty(),
                    SLOT_COEFF_INVERSE,
                    MAX_SUPPLY,
                    UNDO_DEPTH_K),
            "a supplied genesis that cannot be seeded must fail the boot, not disable the tracker");

    assertSame(unreadable, thrown.getCause(), "the original parse failure is preserved");
    assertTrue(
        thrown.getMessage().contains("shelley-genesis"),
        "…and the message names the input the operator supplied: " + thrown.getMessage());
  }

  /**
   * (+) The legitimate genesis boot is untouched: the seed runs exactly once and yields a live
   * tracker at epoch 0 with the genesis constants.
   */
  @Test
  void aSeedableGenesisStillBuildsTheTracker() {
    int[] seedCalls = {0};
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());

    LedgerStateTracker tracker =
        SnapshotLedgerStateFactory.build(
            null,
            null,
            "devnet",
            false,
            Optional.of(
                bootstrap(
                    state -> {
                      seedCalls[0]++;
                      state.seedSnapshots(empty, empty, empty, 0L);
                    })),
            Optional.empty(),
            SLOT_COEFF_INVERSE,
            MAX_SUPPLY,
            UNDO_DEPTH_K);

    assertNotNull(tracker, "the seeded from-genesis tracker is built");
    assertEquals(1, seedCalls[0], "the canonical seed runs exactly once");
    assertEquals(0L, tracker.ledgerState().currentEpoch());
  }

  /**
   * (+) Fail-closed is scoped to a SUPPLIED genesis. A pure relay — no snapshot, no genesis — has
   * asked for nothing and still gets a null tracker rather than an exception.
   */
  @Test
  void aRelayWithNeitherSnapshotNorGenesisStillGetsANullTracker() {
    assertNull(
        SnapshotLedgerStateFactory.build(
            null,
            null,
            "preview",
            true,
            Optional.empty(),
            Optional.empty(),
            SLOT_COEFF_INVERSE,
            MAX_SUPPLY,
            UNDO_DEPTH_K),
        "no genesis was supplied, so there is nothing to fail closed on");
  }

  private static SnapshotLedgerStateFactory.GenesisBootstrap bootstrap(
      java.util.function.Consumer<com.zw3rk.bean.ledger.conway.LedgerState> seed) {
    return new SnapshotLedgerStateFactory.GenesisBootstrap(
        EPOCH_LENGTH, SLOT_COEFF_INVERSE, MAX_SUPPLY, seed);
  }
}
