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

import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.EPOCH_2_START;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.FIRST_AVVM_COIN;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.GENESIS_RESERVES;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.NON_REDEEM_ADDRESS;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.NON_REDEEM_COIN;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.SECOND_AVVM;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.SHELLEY_START;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.byronTx;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.input;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.output;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * GL3 (G3): the Shelley-to-Allegra translation returns the Byron redeem (AVVM) outputs still in the
 * UTxO to the reserves and removes them from the UTxO. The fold returned nothing: on mainnet the
 * reserves from epoch 236 on were 318 200 635 ADA short and 465 redeem outputs stayed live.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: the Byron-to-Shelley translation stashes the UTxO
 * entries whose address is a redeem address ({@code stashedAVVMAddresses}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs:111-118}); the
 * Shelley-to-Allegra translation runs {@code returnRedeemAddrsToReserves} over that stash, which
 * adds the coin of the redeem entries to the reserves and drops them from the UTxO ({@code
 * Shelley/LedgerState/NewEpochState.hs:126-145}, {@code
 * eras/allegra/impl/src/Cardano/Ledger/Allegra/Translation.hs:55-72}); ouroboros-consensus {@code
 * 0ce94ef21} hands it the stash as the UTxO ({@code
 * ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/CanHardFork.hs:434-495}).
 * So a genesis redeem entry spent in Byron is not returned, and a Byron output paid to a redeem
 * address is.
 *
 * <p>The chain ({@link ByronPrefixChain}): in Byron a transaction spends the second genesis redeem
 * entry (300) into 200 to a redeem address and 93 to a non-redeem address (fee 7); the first
 * genesis redeem entry (500) is never spent. Epoch 1 is Shelley (one block at its first slot, so it
 * has no reward update), epoch 2 Allegra: its first block returns 500 + 200.
 */
final class Regression_gl3_the_allegra_translation_returns_the_redeem_stash {

  private static final long BYRON_FEE = 7L;
  private static final long REDEEM_OUTPUT = 200L;
  private static final long RETURNED = FIRST_AVVM_COIN + REDEEM_OUTPUT;

  /** The Byron block and the first Shelley block. */
  private static ByronPrefixChain throughShelley() {
    ByronPrefixChain chain = new ByronPrefixChain();
    chain.apply(
        0L,
        1,
        100L,
        List.of(
            byronTx(
                0x61,
                List.of(input(SECOND_AVVM)),
                List.of(
                    output(SECOND_AVVM.output().address(), REDEEM_OUTPUT),
                    output(NON_REDEEM_ADDRESS, 93L)))));
    chain.apply(1L, 2, SHELLEY_START, List.of());
    return chain;
  }

  private static LedgerAccountingProvider.BoundaryState boundary(ByronPrefixChain chain) {
    return chain.provider().lastBoundaryState().orElseThrow();
  }

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * The first Allegra block finds the 700 lovelace of the two live redeem outputs in the reserves
   * and neither output in the UTxO; the non-redeem output of the spent entry stays.
   */
  @Test
  void theAllegraCrossingReturnsTheLiveRedeemOutputsToTheReserves() {
    ByronPrefixChain chain = throughShelley();
    LedgerAccountingProvider.PotsView shelley = chain.pots();
    LedgerAccountingProvider.BoundaryState inShelley = boundary(chain);
    assertEquals(GENESIS_RESERVES + BYRON_FEE, shelley.reserves(), "the Byron translation");
    assertEquals(NON_REDEEM_COIN + RETURNED + 93L, inShelley.utxoLovelace());

    chain.apply(2L, 3, EPOCH_2_START, List.of());

    LedgerAccountingProvider.PotsView allegra = chain.pots();
    LedgerAccountingProvider.BoundaryState inAllegra = boundary(chain);
    assertEquals(shelley.reserves() + RETURNED, allegra.reserves(), "the stash's coin");
    assertEquals(shelley.treasury(), allegra.treasury());
    assertEquals(shelley.fees(), allegra.fees());
    assertEquals(NON_REDEEM_COIN + 93L, inAllegra.utxoLovelace(), "the stash left the UTxO");
    assertEquals(inShelley.utxoOutputs() - 2, inAllegra.utxoOutputs());
  }

  /**
   * A fold restarted from a checkpoint of its Byron or its Shelley tip returns the same stash: the
   * pre-Conway state carries it (format 4), and the restarted fold ends where the straight one
   * does.
   */
  @ParameterizedTest(name = "restarted after {0} block(s)")
  @ValueSource(ints = {1, 2})
  void aFoldRestartedBeforeTheCrossingReturnsTheSameStash(int blocksBeforeRestart) {
    ByronPrefixChain straight = throughShelley();
    long shelleyReserves = straight.pots().reserves();
    straight.apply(2L, 3, EPOCH_2_START, List.of());

    ByronPrefixChain restarted = new ByronPrefixChain();
    restarted.apply(
        0L,
        1,
        100L,
        List.of(
            byronTx(
                0x61,
                List.of(input(SECOND_AVVM)),
                List.of(
                    output(SECOND_AVVM.output().address(), REDEEM_OUTPUT),
                    output(NON_REDEEM_ADDRESS, 93L)))));
    if (blocksBeforeRestart == 1) {
      restarted.restartFromCheckpoint();
    }
    restarted.apply(1L, 2, SHELLEY_START, List.of());
    if (blocksBeforeRestart == 2) {
      restarted.restartFromCheckpoint();
    }
    restarted.apply(2L, 3, EPOCH_2_START, List.of());

    assertEquals(shelleyReserves + RETURNED, restarted.pots().reserves());
    assertEquals(straight.pots(), restarted.pots());
    assertArrayEquals(straight.provider().checkpoint(), restarted.provider().checkpoint());
  }

  /**
   * A rollback across the crossing puts the stash back in the UTxO and its coin out of the
   * reserves, exactly as before the crossing; folding the Allegra block again returns it again.
   */
  @Test
  void aRollbackAcrossTheCrossingRestoresTheStashAndThePots() {
    ByronPrefixChain chain = throughShelley();
    LedgerAccountingProvider.Frontier shelleyTip = chain.frontier();
    LedgerAccountingProvider.PotsView shelley = chain.pots();
    byte[] inShelley = chain.provider().checkpoint();
    LedgerAccountingProvider.Block allegra = chain.block(2L, 3, EPOCH_2_START, List.of());
    chain.apply(allegra);
    byte[] crossed = chain.provider().checkpoint();

    chain.rollbackTo(shelleyTip);

    assertEquals(shelley, chain.pots());
    assertArrayEquals(inShelley, chain.provider().checkpoint());

    chain.apply(allegra);

    assertEquals(shelley.reserves() + RETURNED, chain.pots().reserves());
    assertArrayEquals(crossed, chain.provider().checkpoint());
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** A Shelley-to-Shelley boundary returns nothing: the redeem outputs stay where they are. */
  @Test
  void aShelleyBoundaryReturnsNothing() {
    ByronPrefixChain chain = throughShelley();
    LedgerAccountingProvider.PotsView shelley = chain.pots();
    LedgerAccountingProvider.BoundaryState inShelley = boundary(chain);

    chain.apply(2L, 2, EPOCH_2_START, List.of());

    assertEquals(shelley, chain.pots());
    assertEquals(inShelley.utxoLovelace(), boundary(chain).utxoLovelace());
    assertEquals(inShelley.utxoOutputs(), boundary(chain).utxoOutputs());
  }

  /**
   * The Byron-to-Shelley translation leaves the redeem outputs in the UTxO: the reserves are the
   * maximum supply less the whole UTxO, its redeem outputs included ({@code ByronTranslation.hs}).
   */
  @Test
  void theShelleyTranslationKeepsTheRedeemOutputsInTheUtxo() {
    ByronPrefixChain chain = throughShelley();

    assertEquals(
        ByronPrefixChain.MAX_SUPPLY - boundary(chain).utxoLovelace(), chain.pots().reserves());
    assertEquals(NON_REDEEM_COIN + RETURNED + 93L, boundary(chain).utxoLovelace());
  }
}
