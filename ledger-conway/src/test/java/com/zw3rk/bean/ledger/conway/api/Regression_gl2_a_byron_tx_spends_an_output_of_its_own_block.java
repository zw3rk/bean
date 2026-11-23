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

import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.FIRST_AVVM;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.FIRST_AVVM_COIN;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.NON_REDEEM_ADDRESS;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.SECOND_AVVM;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.SECOND_AVVM_COIN;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.byronTx;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.input;
import static com.zw3rk.bean.ledger.conway.api.ByronPrefixChain.output;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * GL2 (G2): a Byron transaction may spend an output of an earlier transaction of its own block. The
 * fold resolved every input of a Byron block against the UTxO before the block, so it refused such
 * a transaction ({@code consumes missing live output}; mainnet block 24241) and let a second
 * transaction of a block spend an output the first one had already spent.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/byron/ledger/impl/src/Cardano/Chain/UTxO/Validation.hs}: {@code updateUTxO env as = foldM
 * (updateUTxOTxWitness env) as} ({@code :407-413}) validates each transaction of the body against
 * the UTxO the transactions before it left, and {@code updateUTxOTx} removes the inputs and adds
 * the outputs ({@code :365-369}), so a second spend of an input finds nothing. Each transaction's
 * fee is what its inputs hold above its outputs, and it accrues in the fee pot ({@link
 * Regression_p12_byron_fees_are_in_the_reserves_at_the_translation}).
 */
final class Regression_gl2_a_byron_tx_spends_an_output_of_its_own_block {

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * The first transaction spends the 500-lovelace redeem entry into 493 (fee 7), the second spends
   * those 493 into 490 (fee 3): the block folds and both fees accrue.
   */
  @Test
  void aTransactionSpendingAnOutputOfAnEarlierTransactionOfTheBlockFolds() {
    ByronPrefixChain chain = new ByronPrefixChain();
    LedgerAccountingProvider.ByronTransaction first =
        byronTx(
            0x61,
            List.of(input(FIRST_AVVM)),
            List.of(output(NON_REDEEM_ADDRESS, FIRST_AVVM_COIN - 7)));
    LedgerAccountingProvider.ByronTransaction second =
        byronTx(
            0x62,
            List.of(input(first, 0)),
            List.of(output(NON_REDEEM_ADDRESS, FIRST_AVVM_COIN - 10)));

    LedgerAccountingProvider.ApplyResult applied = chain.apply(0L, 1, 100L, List.of(first, second));

    assertEquals(10L, applied.state().pots().orElseThrow().fees(), "both fees, 7 and 3");
    // The second transaction's output is live: a later block spends it.
    LedgerAccountingProvider.ApplyResult later =
        chain.apply(
            0L,
            1,
            200L,
            List.of(
                byronTx(
                    0x63,
                    List.of(input(second, 0)),
                    List.of(output(NON_REDEEM_ADDRESS, FIRST_AVVM_COIN - 11)))));
    assertEquals(11L, later.state().pots().orElseThrow().fees());
  }

  /** A second transaction of a block that spends what the first one spent is refused. */
  @Test
  void aDoubleSpendWithinABlockIsRefused() {
    ByronPrefixChain chain = new ByronPrefixChain();
    byte[] before = chain.provider().checkpoint();
    LedgerAccountingProvider.ByronTransaction first =
        byronTx(
            0x61,
            List.of(input(FIRST_AVVM)),
            List.of(output(NON_REDEEM_ADDRESS, FIRST_AVVM_COIN - 7)));
    LedgerAccountingProvider.ByronTransaction again =
        byronTx(
            0x62,
            List.of(input(FIRST_AVVM)),
            List.of(output(NON_REDEEM_ADDRESS, FIRST_AVVM_COIN - 9)));

    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class, () -> chain.apply(0L, 1, 100L, List.of(first, again)));

    assertTrue(
        refused.getMessage().startsWith("Byron transaction consumes missing live output"),
        refused.getMessage());
    assertArrayEquals(before, chain.provider().checkpoint(), "the refused block changed nothing");
  }

  // ---- the neighbours ------------------------------------------------------------------------

  /** Two transactions of a block that spend different genesis outputs fold, each with its fee. */
  @Test
  void transactionsSpendingTheUtxoBeforeTheBlockFold() {
    ByronPrefixChain chain = new ByronPrefixChain();

    LedgerAccountingProvider.ApplyResult applied =
        chain.apply(
            0L,
            1,
            100L,
            List.of(
                byronTx(
                    0x61,
                    List.of(input(FIRST_AVVM)),
                    List.of(output(NON_REDEEM_ADDRESS, FIRST_AVVM_COIN - 7))),
                byronTx(
                    0x62,
                    List.of(input(SECOND_AVVM)),
                    List.of(output(NON_REDEEM_ADDRESS, SECOND_AVVM_COIN - 5)))));

    assertEquals(12L, applied.state().pots().orElseThrow().fees());
  }

  /**
   * An input that names an output of a LATER transaction of the block is missing: the block's
   * transactions are folded in order.
   */
  @Test
  void aTransactionSpendingAnOutputOfALaterTransactionOfTheBlockIsRefused() {
    ByronPrefixChain chain = new ByronPrefixChain();
    LedgerAccountingProvider.ByronTransaction producer =
        byronTx(
            0x61,
            List.of(input(FIRST_AVVM)),
            List.of(output(NON_REDEEM_ADDRESS, FIRST_AVVM_COIN - 7)));
    LedgerAccountingProvider.ByronTransaction early =
        byronTx(
            0x62,
            List.of(input(producer, 0)),
            List.of(output(NON_REDEEM_ADDRESS, FIRST_AVVM_COIN - 10)));

    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () -> chain.apply(0L, 1, 100L, List.of(early, producer)));

    assertTrue(
        refused.getMessage().startsWith("Byron transaction consumes missing live output"),
        refused.getMessage());
  }

  /** An input that names no output at all is refused. */
  @Test
  void aTransactionSpendingAnOutputThatNeverExistedIsRefused() {
    ByronPrefixChain chain = new ByronPrefixChain();
    byte[] nowhere = new byte[32];
    nowhere[0] = 0x7F;

    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                chain.apply(
                    0L,
                    1,
                    100L,
                    List.of(
                        byronTx(
                            0x61,
                            List.of(new InputRef(nowhere, 0L)),
                            List.of(output(NON_REDEEM_ADDRESS, 1L))))));

    assertTrue(
        refused.getMessage().startsWith("Byron transaction consumes missing live output"),
        refused.getMessage());
  }
}
