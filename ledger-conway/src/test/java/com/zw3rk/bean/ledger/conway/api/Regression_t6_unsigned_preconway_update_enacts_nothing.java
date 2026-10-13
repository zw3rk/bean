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

import com.zw3rk.bean.ledger.conway.api.PreConwayUpdateFold.Tx;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>T6</b>): the from-genesis accounting fold counted every key of a pre-Conway
 * {@code update} as a genesis vote. A quorum of proposals that nobody with authority made was
 * tallied, and the next epoch boundary wrote its values into the parameters the provider serves.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}. Every proposer is a genesis key: {@code
 * Map.isSubmapOfBy (\_ _ -> True) pup genDelegs ?! NonGenesisUpdatePPUP} ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:163-168}). The delegate of every
 * proposing genesis key is a required witness of the transaction: {@code witsVKeyNeededGenDelegs}
 * ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:188-201}), which {@code
 * validateNeededWitnesses} wants among the keys that signed it ({@code Shelley/Rules/Utxow.hs:323,
 * :423-434}). A transaction that fails either is invalid, and so is the block that carries it. The
 * same at {@code cardano-ledger-conway-1.22.1.0} ({@code Ppup.hs:166-171}, {@code UTxO.hs:200-213},
 * {@code Utxow.hs:321, :421-432}).
 *
 * <p>Both tests fold a block through {@code apply(Block)}, which is given no witness set. The fold
 * cannot see a signature there, so it must refuse the block and say so; it must never count the
 * proposals. The signed neighbours are in {@code Regression_t6_preconway_update_authority}.
 */
final class Regression_t6_unsigned_preconway_update_enacts_nothing {

  private static final long FORGED_MIN_FEE_A = 99L;

  /** Five keys that are no genesis keys reach the quorum of five by naming themselves. */
  @Test
  void aQuorumOfKeysThatAreNoGenesisKeysEnactsNothing() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    String[] strangers = new String[5];
    for (int index = 0; index < strangers.length; index++) {
      strangers[index] = String.format("%02x", 0x11 * (index + 1)).repeat(28);
    }
    assertEnactsNothing(fold, fold.update(0L, FORGED_MIN_FEE_A, strangers));
  }

  /** The genesis-key hashes are public: naming all seven is not their delegates signing. */
  @Test
  void aQuorumOfGenesisKeysWithoutASignatureEnactsNothing() {
    PreConwayUpdateFold fold = PreConwayUpdateFold.fromGenesis();
    assertEnactsNothing(
        fold, fold.update(0L, FORGED_MIN_FEE_A, PreConwayUpdateFold.genesisKeys(7)));
  }

  /**
   * Folds the block that carries {@code forged} in epoch 0, then the first block of epoch 1, whose
   * boundary enacts whatever the genesis quorum voted in epoch 0.
   */
  private static void assertEnactsNothing(PreConwayUpdateFold fold, Tx forged) {
    LedgerAccountingProvider.Block carrying = fold.block(10L, forged);
    boolean refused = false;
    try {
      fold.provider.apply(carrying);
      fold.applied(carrying, forged);
    } catch (IllegalArgumentException expected) {
      refused = true;
    }
    LedgerAccountingProvider.Block nextEpoch = fold.block(PreConwayUpdateFold.EPOCH_SLOTS + 1L);
    fold.provider.apply(nextEpoch);
    fold.applied(nextEpoch);

    assertEquals(
        PreConwayUpdateFold.GENESIS_MIN_FEE_A,
        fold.minFeeA(),
        "minFeeA after the boundary that enacts the votes of epoch 0");
    assertTrue(refused, "the block that carries the unsigned update is refused");
  }
}
