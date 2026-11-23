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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.GenesisKeysFixture;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.api.PreConwayUpdateFold.Tx;
import java.math.BigInteger;
import java.util.List;
import java.util.SortedMap;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * GL4 (G4): a pre-Conway parameter update the genesis keys adopt moves the parameters the reward
 * update reads: the update that rewards an epoch reads the decentralisation parameter {@code d} and
 * the reward constants ({@code rho}, {@code tau}) in force during that epoch. The fold staged no
 * reward parameters for an adopted pre-Conway update at all, and kept the genesis {@code d} (1 on
 * mainnet) for the whole fold, so every Shelley-to-Alonzo epoch had the efficiency of a fully
 * federated one.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs}: the pulser reads
 * {@code pr = es ^. prevPParamsEpochStateL} ({@code :120}), the parameters of the epoch before the
 * one it pulses in, i.e. of the epoch it rewards; {@code deltaR1 = floor (min 1 eta * rho *
 * reserves)} with {@code eta = 1} when {@code d >= 0.8} and {@code blocksMade / expectedBlocks}
 * otherwise, {@code expectedBlocks = floor ((1 - d) * f * slotsPerEpoch)} ({@code :121-138}); the
 * treasury takes {@code floor (tau * (fees + deltaR1))} ({@code :139-140}). An update adopted at a
 * boundary is in force from the epoch entered ({@code Shelley/Rules/Epoch.hs}, {@code prevPParams}
 * and {@code curPParams} step at NEWEPOCH).
 *
 * <p>The chain ({@link PreConwayUpdateFold}, Shelley, {@code d = 1}, {@code rho} 0.003, {@code tau}
 * 0.2, randomness window 1600 slots): five genesis keys propose in epoch 0 and the boundary into
 * epoch 1 adopts the update. Every epoch has a block past its window, so each boundary applies an
 * update. Its blocks name no issuer, so no block is made: under {@code d < 0.8} the efficiency is
 * 0. The boundary into epoch 2 rewards epoch 0 (the genesis parameters), the boundary into epoch 3
 * rewards epoch 1 (the adopted ones); epoch 1 has no transaction, so its fee snapshot is empty.
 */
final class Regression_gl4_an_adopted_preconway_update_moves_the_reward_parameters {

  private static final long WINDOW = 1_600L;

  /** Folds epochs 0 to 3 with {@code fields} adopted at the boundary into epoch 1. */
  private static Folded fold(SortedMap<Integer, byte[]> fields) {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    Tx update = fold.update(0L, fields, PreConwayUpdateFold.genesisKeys(5));
    LedgerAccountingProvider.Block voted = fold.block(10L, update);
    fold.provider.apply(
        voted,
        List.of(
            GenesisKeysFixture.witnessSet(
                update.transactionId(), PreConwayUpdateFold.delegates(5))));
    fold.applied(voted, update);
    empty(fold, WINDOW + 1L);
    LedgerAccountingProvider.PotsView[] afterBoundary = new LedgerAccountingProvider.PotsView[4];
    for (int epoch = 1; epoch <= 3; epoch++) {
      long first = epoch * PreConwayUpdateFold.EPOCH_SLOTS;
      afterBoundary[epoch] = empty(fold, first + 1L).state().pots().orElseThrow();
      empty(fold, first + WINDOW + 1L);
    }
    return new Folded(fold, afterBoundary);
  }

  private record Folded(
      PreConwayUpdateFold fold, LedgerAccountingProvider.PotsView[] afterBoundary) {

    /** What the boundary into {@code epoch} added to the treasury. */
    long treasuryGrowth(int epoch) {
      return afterBoundary[epoch].treasury() - afterBoundary[epoch - 1].treasury();
    }

    /**
     * The fee snapshot the update applied at the boundary into {@code epoch} consumes: the fee pot
     * SNAP froze at the boundary before ({@code ssFee}, after that boundary's own update took its
     * snapshot out of the pot).
     */
    long feeSnapshot(int epoch) {
      return afterBoundary[epoch - 1].fees();
    }

    /** The reserves its pulser read: no transaction precedes the pulser start of any epoch. */
    long reservesRead(int epoch) {
      return afterBoundary[epoch - 1].reserves();
    }
  }

  private static LedgerAccountingProvider.ApplyResult empty(PreConwayUpdateFold fold, long slot) {
    LedgerAccountingProvider.Block block = fold.block(slot);
    LedgerAccountingProvider.ApplyResult applied = fold.provider.apply(block);
    fold.applied(block);
    return applied;
  }

  /** {@code floor (tau * (fees + floor (rho * reserves)))} for full efficiency. */
  private static long tax(
      long fees, long reserves, long rhoNum, long rhoDen, long tauNum, long tauDen) {
    long expansion =
        BigInteger.valueOf(reserves)
            .multiply(BigInteger.valueOf(rhoNum))
            .divide(BigInteger.valueOf(rhoDen))
            .longValueExact();
    return BigInteger.valueOf(fees + expansion)
        .multiply(BigInteger.valueOf(tauNum))
        .divide(BigInteger.valueOf(tauDen))
        .longValueExact();
  }

  private static byte[] unitInterval(long numerator, long denominator) {
    return new CborWriter()
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(numerator)
        .writeUInt(denominator)
        .toByteArray();
  }

  private static SortedMap<Integer, byte[]> fields(Object... keyAndValue) {
    SortedMap<Integer, byte[]> fields = new TreeMap<>();
    for (int i = 0; i < keyAndValue.length; i += 2) {
      fields.put((Integer) keyAndValue[i], (byte[]) keyAndValue[i + 1]);
    }
    return fields;
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * The genesis keys adopt {@code d = 0}. The update rewarding epoch 1 reads it: no block was made
   * and the efficiency is 0, so there is no monetary expansion, and with an empty fee pot the
   * treasury and the reserves do not move. With the genesis {@code d = 1} the treasury would take a
   * fifth of {@code 0.003} of the reserves.
   */
  @Test
  void anAdoptedDecentralisationIsReadByTheUpdateRewardingItsEpoch() {
    Folded folded = fold(fields(12, unitInterval(0, 1)));

    assertEquals(0L, folded.feeSnapshot(3), "epoch 1 has no fee");
    assertEquals(0L, folded.treasuryGrowth(3), "d = 0, no block made: eta = 0, no expansion");
    assertEquals(folded.afterBoundary[2].reserves(), folded.afterBoundary[3].reserves());
    assertEquals(
        Ratio.of(0, 1).toString(),
        folded.fold.provider.lastBoundaryState().orElseThrow().decentralisation(),
        "the d in force");
  }

  /**
   * The genesis keys adopt {@code rho = 1/1000} and {@code tau = 1/10}. The update rewarding epoch
   * 1 expands the reserves by a thousandth and the treasury takes a tenth of it.
   */
  @Test
  void adoptedRewardConstantsAreReadByTheUpdateRewardingTheirEpoch() {
    Folded folded = fold(fields(10, unitInterval(1, 1_000), 11, unitInterval(1, 10)));

    assertEquals(
        tax(folded.feeSnapshot(3), folded.reservesRead(3), 1, 1_000, 1, 10),
        folded.treasuryGrowth(3));
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /**
   * The update rewarding epoch 0, applied at the boundary into epoch 2 after the adoption, still
   * reads epoch 0's parameters: the genesis {@code d = 1}, {@code rho} 0.003 and {@code tau} 0.2.
   */
  @Test
  void theUpdateRewardingTheEpochBeforeTheAdoptionReadsTheGenesisParameters() {
    for (SortedMap<Integer, byte[]> adopted :
        List.of(
            fields(12, unitInterval(0, 1)),
            fields(10, unitInterval(1, 1_000), 11, unitInterval(1, 10)))) {
      Folded folded = fold(adopted);

      assertTrue(folded.feeSnapshot(2) > 0L, "epoch 0 holds the update's fee");
      assertEquals(
          tax(folded.feeSnapshot(2), folded.reservesRead(2), 3, 1_000, 1, 5),
          folded.treasuryGrowth(2));
    }
  }

  /** An update that leaves the reward parameters alone leaves the reward update alone. */
  @Test
  void anUpdateOfAnotherParameterKeepsTheGenesisRewardParameters() {
    Folded folded =
        fold(
            fields(
                0,
                new CborWriter()
                    .writeUInt(PreConwayUpdateFold.GENESIS_MIN_FEE_A + 1)
                    .toByteArray()));

    assertEquals(
        tax(folded.feeSnapshot(3), folded.reservesRead(3), 3, 1_000, 1, 5),
        folded.treasuryGrowth(3));
  }
}
