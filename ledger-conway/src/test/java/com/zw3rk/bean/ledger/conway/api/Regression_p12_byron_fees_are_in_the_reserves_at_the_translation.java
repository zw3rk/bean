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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * P12, the fee half: the fees of Byron transactions are in the reserves of the first Shelley state,
 * and its fee pot is empty. The fold kept them in the fee pot across the translation, so the first
 * Shelley reward updates taxed them and the reserves were short by them.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/API/ByronTranslation.hs}: {@code reserves =
 * maxLovelaceSupply <-> sumCoinUTxO utxoShelley} ({@code :137-139}), {@code utxosFees = Coin 0}
 * ({@code :166}) and {@code esSnapshots = emptySnapShots} ({@code :149}), whose {@code ssFee} is
 * zero. A Byron fee is what a transaction's inputs hold above its outputs: it leaves the UTxO and
 * is counted nowhere else. {@code cardano-ledger-conway-1.22.1.0} has the same text at the same
 * lines.
 */
final class Regression_p12_byron_fees_are_in_the_reserves_at_the_translation {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  /** The two funded Byron entries of the shared fixture: 30,000,000,000,000,000 and 500. */
  private static final long BYRON_TOTAL = 30_000_000_000_000_500L;

  private static final long GENESIS_RESERVES = MAX_SUPPLY - BYRON_TOTAL;

  private static final long BYRON_FEE = 7L;

  /** One Byron epoch of 21,600 slots, then the Shelley era. */
  private static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(1L, 21_600L, 21_600L, 86_400L);

  // ---- fails before the fix ------------------------------------------------------------------

  /**
   * A Byron transaction pays 7 lovelace. The first Shelley block finds an empty fee pot and the 7
   * lovelace in the reserves; the first Shelley reward update draws on those reserves and consumes
   * no fee.
   */
  @Test
  void theTranslationMovesTheByronFeesIntoTheReserves() {
    Chain chain = new Chain();
    LedgerAccountingProvider.ApplyResult byron = chain.apply(0L, 1, 100L, List.of(spend()));
    assertEquals(BYRON_FEE, byron.state().pots().orElseThrow().fees(), "accrued through Byron");

    LedgerAccountingProvider.ApplyResult shelley = chain.apply(1L, 2, 21_600L, List.of());

    LedgerAccountingProvider.PotsView translated = shelley.state().pots().orElseThrow();
    assertEquals(0L, translated.fees(), "utxosFees = Coin 0");
    assertEquals(0L, translated.treasury(), "casTreasury = Coin 0");
    assertEquals(GENESIS_RESERVES + BYRON_FEE, translated.reserves(), "max supply less the UTxO");

    // HC18: a block after the randomness stabilisation window starts epoch 1's reward pulser.
    chain.apply(1L, 2, 21_600L + PULSER_WAITS_THROUGH + 1L, List.of());
    LedgerAccountingProvider.ApplyResult next = chain.apply(2L, 2, 108_000L, List.of());

    long tax =
        BigInteger.valueOf(GENESIS_RESERVES + BYRON_FEE)
                .multiply(BigInteger.valueOf(3))
                .divide(BigInteger.valueOf(1_000))
                .longValueExact()
            / 5L;
    LedgerAccountingProvider.PotsView pots = next.state().pots().orElseThrow();
    assertEquals(tax, pots.treasury(), "tau of the expansion of the translated reserves");
    assertEquals(GENESIS_RESERVES + BYRON_FEE - tax, pots.reserves());
    assertEquals(0L, pots.fees());
  }

  /** A rollback across the translation restores the Byron pots, and the replay translates again. */
  @Test
  void aRollbackAcrossTheTranslationRestoresTheByronPots() {
    Chain chain = new Chain();
    chain.apply(0L, 1, 100L, List.of(spend()));
    LedgerAccountingProvider.Frontier byronTip = chain.provider.state().frontier();
    byte[] inByron = chain.provider.checkpoint();
    LedgerAccountingProvider.Block shelley = chain.block(1L, 2, 21_600L, List.of());
    chain.provider.apply(shelley);
    byte[] translated = chain.provider.checkpoint();

    chain.provider.rollbackTo(byronTip);
    assertArrayEquals(inByron, chain.provider.checkpoint());
    assertEquals(BYRON_FEE, chain.provider.state().pots().orElseThrow().fees());

    chain.provider.apply(shelley);
    assertArrayEquals(translated, chain.provider.checkpoint());
  }

  // ---- the neighbour -------------------------------------------------------------------------

  /** Through Byron the fee stays where the fold accrues it and the reserves do not move. */
  @Test
  void aByronFeeAccruesAndLeavesTheReservesAloneUntilTheTranslation() {
    Chain chain = new Chain();

    LedgerAccountingProvider.ApplyResult byron = chain.apply(0L, 1, 100L, List.of(spend()));
    LedgerAccountingProvider.ApplyResult later = chain.apply(0L, 1, 200L, List.of());

    for (LedgerAccountingProvider.ApplyResult applied : List.of(byron, later)) {
      LedgerAccountingProvider.PotsView pots = applied.state().pots().orElseThrow();
      assertEquals(BYRON_FEE, pots.fees());
      assertEquals(GENESIS_RESERVES, pots.reserves());
      assertEquals(0L, pots.treasury());
    }
  }

  // ---- helpers -------------------------------------------------------------------------------

  /** Spends the 500-lovelace AVVM entry of the shared fixture into one output of 493. */
  private static LedgerAccountingProvider.ByronTransaction spend() {
    ByronGenesisUtxo.GenesisEntry avvm =
        ByronGenesisUtxo.avvmEntry(
            Base64.getUrlDecoder().decode("-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk="), 500L);
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) 0x51);
    return new LedgerAccountingProvider.ByronTransaction(
        id,
        List.of(new InputRef(avvm.input().txId(), avvm.input().index())),
        List.of(
            new LedgerTransactionProjection.Output(
                avvm.output().address(),
                new LedgerTransactionProjection.Value(500L - BYRON_FEE, List.of()))));
  }

  /** A from-genesis fold of the shared fixture. */
  private static final class Chain {
    private final LedgerAccountingProvider.ChainIdentity identity;
    private final LedgerAccountingProvider provider;
    private LedgerAccountingProvider.Point tip;
    private long nextBlockNo;

    Chain() {
      LedgerAccountingProvider.GenesisInputs inputs =
          LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
      identity = LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
      provider =
          LedgerAccountingProvider.fromGenesis(
              identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(8), inputs);
    }

    LedgerAccountingProvider.Block block(
        long epoch,
        int protocolMajor,
        long slot,
        List<LedgerAccountingProvider.BlockTransaction> transactions) {
      byte[] hash = new byte[32];
      Arrays.fill(hash, (byte) (0x40 + nextBlockNo));
      return new LedgerAccountingProvider.Block(
          identity,
          nextBlockNo,
          Optional.ofNullable(tip),
          new LedgerAccountingProvider.Point(slot, hash),
          epoch,
          protocolMajor,
          0,
          null,
          transactions);
    }

    LedgerAccountingProvider.ApplyResult apply(
        long epoch,
        int protocolMajor,
        long slot,
        List<LedgerAccountingProvider.BlockTransaction> transactions) {
      LedgerAccountingProvider.Block block = block(epoch, protocolMajor, slot, transactions);
      LedgerAccountingProvider.ApplyResult applied = provider.apply(block);
      tip = block.point();
      nextBlockNo++;
      return applied;
    }
  }
}
