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

import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.ledger.conway.api.LedgerDryRun.InputRef;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Test fixture: a from-genesis accounting fold with a Byron prefix, driven one hand-built block at
 * a time, as {@link Regression_p12_byron_fees_are_in_the_reserves_at_the_translation} folds it.
 *
 * <p>The shared genesis of {@link LedgerAccountingGenesisSeedCodecTest} with one change: its second
 * redeem (AVVM) entry holds {@value #SECOND_AVVM_COIN} lovelace instead of nothing, so the Byron
 * genesis has two funded redeem outputs ({@link #FIRST_AVVM} of 500 and {@link #SECOND_AVVM})
 * beside the non-redeem output of 30 000 000 000 000 000. One Byron epoch of 21 600 slots, then
 * epochs of 86 400 ({@link #SCHEDULE}): epoch 1 starts at slot {@value #SHELLEY_START}, epoch 2 at
 * {@value #EPOCH_2_START}.
 */
final class ByronPrefixChain {

  static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  static final long FIRST_AVVM_COIN = 500L;
  static final long SECOND_AVVM_COIN = 300L;
  static final long NON_REDEEM_COIN = 30_000_000_000_000_000L;
  static final long GENESIS_RESERVES =
      MAX_SUPPLY - NON_REDEEM_COIN - FIRST_AVVM_COIN - SECOND_AVVM_COIN;
  static final long SHELLEY_START = 21_600L;
  static final long EPOCH_2_START = SHELLEY_START + 86_400L;

  static final LedgerAccountingProvider.EpochSchedule SCHEDULE =
      new LedgerAccountingProvider.EpochSchedule(1L, SHELLEY_START, 21_600L, 86_400L);

  /** The genesis redeem entry of 500 lovelace. */
  static final ByronGenesisUtxo.GenesisEntry FIRST_AVVM =
      ByronGenesisUtxo.avvmEntry(
          Base64.getUrlDecoder().decode("-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk="),
          FIRST_AVVM_COIN);

  /** The genesis redeem entry of {@value #SECOND_AVVM_COIN} lovelace. */
  static final ByronGenesisUtxo.GenesisEntry SECOND_AVVM =
      ByronGenesisUtxo.avvmEntry(
          Base64.getUrlDecoder().decode("-0Np4pyTOWF26iXWVIvu6fhz9QupwWRS2hcCaOEYlw0="),
          SECOND_AVVM_COIN);

  /** A Byron address that is no redeem address: the genesis's funded non-AVVM address. */
  static final byte[] NON_REDEEM_ADDRESS =
      HexFormat.of()
          .parseHex(
              "82d818582483581c5d5e698eba3dd9452add99a1af9461beb0ba61b8bece26e7399878dda1024102001a36d41aba");

  final LedgerAccountingProvider.ChainIdentity identity;
  private LedgerAccountingProvider provider;
  private LedgerAccountingProvider.Point tip;
  private long nextBlockNo;

  /** A fold whose first block is numbered {@code firstBlockNo}. */
  ByronPrefixChain(long firstBlockNo) {
    LedgerAccountingProvider.GenesisInputs shared =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(SCHEDULE);
    String from = "\"-0Np4pyTOWF26iXWVIvu6fhz9QupwWRS2hcCaOEYlw0=\": \"0\"";
    if (shared.byronJson().indexOf(from) < 0
        || shared.byronJson().indexOf(from) != shared.byronJson().lastIndexOf(from)) {
      throw new IllegalStateException("the shared Byron genesis no longer holds " + from);
    }
    String byron =
        shared
            .byronJson()
            .replace(
                from,
                "\"-0Np4pyTOWF26iXWVIvu6fhz9QupwWRS2hcCaOEYlw0=\": \"" + SECOND_AVVM_COIN + "\"");
    LedgerAccountingProvider.GenesisInputs inputs =
        new LedgerAccountingProvider.GenesisInputs(
            byron, shared.shelleyJson(), shared.alonzoJson(), shared.conwayJson(), SCHEDULE);
    identity = LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    provider =
        LedgerAccountingProvider.fromGenesis(
            identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(8), inputs);
    nextBlockNo = firstBlockNo;
  }

  ByronPrefixChain() {
    this(0L);
  }

  LedgerAccountingProvider provider() {
    return provider;
  }

  /** The block numbered {@code blockNo} on the fold's tip. */
  LedgerAccountingProvider.Block block(
      long blockNo,
      long epoch,
      int protocolMajor,
      long slot,
      List<LedgerAccountingProvider.BlockTransaction> transactions) {
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0x40);
    hash[0] = (byte) (blockNo >>> 8);
    hash[1] = (byte) blockNo;
    hash[31] = (byte) slot;
    return new LedgerAccountingProvider.Block(
        identity,
        blockNo,
        Optional.ofNullable(tip),
        new LedgerAccountingProvider.Point(slot, hash),
        epoch,
        protocolMajor,
        0,
        null,
        transactions);
  }

  /** The next block on the fold's tip. */
  LedgerAccountingProvider.Block block(
      long epoch,
      int protocolMajor,
      long slot,
      List<LedgerAccountingProvider.BlockTransaction> transactions) {
    return block(nextBlockNo, epoch, protocolMajor, slot, transactions);
  }

  /** Folds {@code block} and moves the tip to it. */
  LedgerAccountingProvider.ApplyResult apply(LedgerAccountingProvider.Block block) {
    LedgerAccountingProvider.ApplyResult applied = provider.apply(block);
    tip = block.point();
    nextBlockNo = block.blockNo() + 1;
    return applied;
  }

  /** Builds and folds the next block. */
  LedgerAccountingProvider.ApplyResult apply(
      long epoch,
      int protocolMajor,
      long slot,
      List<LedgerAccountingProvider.BlockTransaction> transactions) {
    return apply(block(epoch, protocolMajor, slot, transactions));
  }

  /** The frontier of the fold's tip. */
  LedgerAccountingProvider.Frontier frontier() {
    return provider.state().frontier();
  }

  /** Rolls back to {@code target} and continues from there. */
  void rollbackTo(LedgerAccountingProvider.Frontier target) {
    provider.rollbackTo(target);
    tip = target.point().orElse(null);
    nextBlockNo = target.blockNo().orElse(-1L) + 1L;
  }

  /** Continues from a checkpoint of the fold, as a restarted indexer would. */
  void restartFromCheckpoint() {
    provider = LedgerAccountingProvider.restore(identity, provider.checkpoint());
  }

  LedgerAccountingProvider.PotsView pots() {
    return provider.state().pots().orElseThrow();
  }

  /** A Byron transaction {@code id} (filled with {@code idFill}) spending {@code inputs}. */
  static LedgerAccountingProvider.ByronTransaction byronTx(
      int idFill, List<InputRef> inputs, List<LedgerTransactionProjection.Output> outputs) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) idFill);
    return new LedgerAccountingProvider.ByronTransaction(id, inputs, outputs);
  }

  /** The input that spends {@code entry}. */
  static InputRef input(ByronGenesisUtxo.GenesisEntry entry) {
    return new InputRef(entry.input().txId(), entry.input().index());
  }

  /** The input that spends output {@code index} of {@code transaction}. */
  static InputRef input(LedgerAccountingProvider.ByronTransaction transaction, long index) {
    return new InputRef(transaction.transactionId(), index);
  }

  /** An output of {@code coin} lovelace to {@code address}. */
  static LedgerTransactionProjection.Output output(byte[] address, long coin) {
    return new LedgerTransactionProjection.Output(
        address, new LedgerTransactionProjection.Value(coin, List.of()));
  }
}
