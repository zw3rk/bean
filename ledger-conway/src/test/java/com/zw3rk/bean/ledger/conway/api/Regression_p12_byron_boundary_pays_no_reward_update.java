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
package com.zw3rk.bean.ledger.conway.api;

import static com.zw3rk.bean.ledger.conway.api.LedgerAccountingGenesisSeedCodecTest.PULSER_WAITS_THROUGH;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * P12: an epoch boundary crossed while the fold is still in Byron pays no reward update. The fold
 * ran the Shelley reward rule at every boundary from the genesis seed on; with the decentralisation
 * parameter of the Shelley genesis at or above 4/5 the efficiency is one, so each Byron boundary
 * moved {@code floor(tau * floor(rho * reserves))} from the reserves into the treasury.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: a Byron ledger state has no pots. The first
 * Shelley state is built by {@code translateToShelleyLedgerStateFromUtxo} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:98-181}): {@code nesRu =
 * SNothing} ({@code :109}), {@code casTreasury = Coin 0} ({@code :146}) and {@code reserves =
 * maxLovelaceSupply <-> sumCoinUTxO utxoShelley} ({@code :137-139}). NEWEPOCH applies a reward
 * update only when one exists ({@code Shelley/Rules/NewEpoch.hs:158-164}, {@code SNothing -> pure
 * es}), so the first update is the one of the first Shelley epoch. {@code
 * cardano-ledger-conway-1.22.1.0} has the same text at the same lines of {@code
 * ByronTranslation.hs} and at {@code NewEpoch.hs:161-167}.
 */
final class Regression_p12_byron_boundary_pays_no_reward_update {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  /** The two funded Byron entries of the shared fixture: 30,000,000,000,000,000 and 500. */
  private static final long BYRON_TOTAL = 30_000_000_000_000_500L;

  private static final long GENESIS_RESERVES = MAX_SUPPLY - BYRON_TOTAL;

  /** {@code floor(tau * floor(rho * reserves))} of the genesis reserves: rho 0.003, tau 0.2. */
  private static final long FIRST_TAX =
      BigInteger.valueOf(GENESIS_RESERVES)
              .multiply(BigInteger.valueOf(3))
              .divide(BigInteger.valueOf(1_000))
              .longValueExact()
          / 5L;

  /** Three Byron epochs of 21,600 slots, then the Shelley era. */
  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(3L, 64_800L, 21_600L, 86_400L);

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * Byron blocks in epochs 0, 1 and 2: each boundary leaves the treasury empty and the reserves
   * what the genesis left, and reports no reward. The shared Shelley genesis has {@code
   * decentralisationParam} 1, {@code rho} 0.003 and {@code tau} 0.2.
   */
  @Test
  void aByronEpochBoundaryMovesNothingIntoTheTreasury() {
    Chain chain = new Chain(SCHEDULE);

    chain.apply(0L, 1, 100L);
    for (long epoch = 1L; epoch <= 2L; epoch++) {
      LedgerAccountingProvider.ApplyResult applied = chain.apply(epoch, 1, epoch * 21_600L);

      assertEquals(1, applied.boundaries().size());
      LedgerAccountingProvider.BoundaryResult boundary = applied.boundaries().getFirst();
      assertEquals(epoch, boundary.enteredEpoch());
      assertTrue(boundary.rewardDeltas().isEmpty(), "a Byron boundary pays no reward");
      assertEquals(0L, boundary.completedEpoch().rewardsPaid());
      LedgerAccountingProvider.PotsView pots = applied.state().pots().orElseThrow();
      assertEquals(0L, pots.treasury(), "no treasury tax in Byron, boundary into " + epoch);
      assertEquals(GENESIS_RESERVES, pots.reserves(), "the reserves are the genesis reserves");
      assertEquals(0L, pots.fees());
    }
  }

  /**
   * The boundary into the first Shelley epoch is the translation from Byron, not a NEWEPOCH with a
   * reward update: the first Shelley block finds the treasury empty.
   */
  @Test
  void theBoundaryIntoTheFirstShelleyEpochPaysNoRewardUpdate() {
    Chain chain = new Chain(SCHEDULE);
    chain.apply(0L, 1, 100L);
    chain.apply(1L, 1, 21_600L);
    chain.apply(2L, 1, 43_200L);

    LedgerAccountingProvider.ApplyResult shelley = chain.apply(3L, 2, 64_800L);

    assertEquals("SHELLEY", shelley.state().era());
    assertTrue(shelley.boundaries().getFirst().rewardDeltas().isEmpty());
    LedgerAccountingProvider.PotsView pots = shelley.state().pots().orElseThrow();
    assertEquals(0L, pots.treasury(), "casTreasury = Coin 0 at the translation");
    assertEquals(GENESIS_RESERVES, pots.reserves());
  }

  /**
   * The first boundary between two Shelley epochs after a Byron prefix pays one reward update, on
   * the reserves the translation left: with no pool and an efficiency of one the treasury takes
   * {@code floor(tau * floor(rho * reserves))} and the reserves lose exactly that.
   */
  @Test
  void theFirstShelleyBoundaryAfterByronPaysOneTaxOnTheGenesisReserves() {
    Chain chain = new Chain(SCHEDULE);
    chain.apply(0L, 1, 100L);
    chain.apply(1L, 1, 21_600L);
    chain.apply(2L, 1, 43_200L);
    chain.apply(3L, 2, 64_800L);
    // HC18: a block after the randomness stabilisation window starts epoch 3's reward pulser.
    chain.apply(3L, 2, 64_800L + PULSER_WAITS_THROUGH + 1L);

    LedgerAccountingProvider.ApplyResult next = chain.apply(4L, 2, 151_200L);

    LedgerAccountingProvider.PotsView pots = next.state().pots().orElseThrow();
    assertEquals(FIRST_TAX, pots.treasury(), "tau of one monetary expansion");
    assertEquals(GENESIS_RESERVES - FIRST_TAX, pots.reserves());
    assertEquals(
        new LedgerAccountingProvider.PotsView(0L, GENESIS_RESERVES, 0L),
        next.boundaries().getFirst().completedEpoch().pots(),
        "the pots the first Shelley epoch was held with");
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /**
   * A network without a Byron prefix: the boundary out of its first epoch, a Shelley epoch, pays
   * the reward update, before and after the fix.
   */
  @Test
  void aShelleyBoundaryPaysTheTreasuryTax() {
    Chain chain = new Chain(new LedgerAccountingProvider.EpochSchedule(0L, 0L, 86_400L, 86_400L));
    chain.apply(0L, 2, PULSER_WAITS_THROUGH + 1L); // HC18: after the window, so epoch 0 pulses

    LedgerAccountingProvider.ApplyResult next = chain.apply(1L, 2, 86_400L);

    assertTrue(FIRST_TAX > 0L);
    LedgerAccountingProvider.PotsView pots = next.state().pots().orElseThrow();
    assertEquals(FIRST_TAX, pots.treasury(), "tau of the monetary expansion");
    assertEquals(GENESIS_RESERVES - FIRST_TAX, pots.reserves());
  }

  // ---- helpers -------------------------------------------------------------------------------

  /** A from-genesis fold of the shared fixture, one empty block at a time. */
  private static final class Chain {
    private final LedgerAccountingProvider.ChainIdentity identity;
    private final LedgerAccountingProvider provider;
    private LedgerAccountingProvider.Point tip;
    private long nextBlockNo;

    Chain(LedgerAccountingProvider.EpochSchedule schedule) {
      LedgerAccountingProvider.GenesisInputs inputs =
          LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
      identity = LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
      provider =
          LedgerAccountingProvider.fromGenesis(
              identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(8), inputs);
    }

    LedgerAccountingProvider.ApplyResult apply(long epoch, int protocolMajor, long slot) {
      byte[] hash = new byte[32];
      Arrays.fill(hash, (byte) (0x40 + nextBlockNo));
      LedgerAccountingProvider.Point point = new LedgerAccountingProvider.Point(slot, hash);
      LedgerAccountingProvider.ApplyResult applied =
          provider.apply(
              new LedgerAccountingProvider.Block(
                  identity,
                  nextBlockNo++,
                  Optional.ofNullable(tip),
                  point,
                  epoch,
                  protocolMajor,
                  0,
                  null,
                  List.of()));
      tip = point;
      return applied;
    }
  }
}
