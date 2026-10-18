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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CollateralFeeSource;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * W42-DEV-8: a certified closure entry with {@code is_valid = false} forfeits collateral, and the σ
 * fold accrues that fee instead of quarantining.
 *
 * <p>The fee is {@code collAdaBalance} (cardano-ledger {@code 9df9f98c} {@code
 * Babbage/Collateral.hs:30-41}, added by {@code Babbage/Rules/Utxo.hs:489-499}). The record key is
 * the certifying ranking block's point plus the transaction id, which {@code
 * LedgerStateTracker.accrueForfeitedCollateral} reads. A collateral input created by an earlier
 * closure entry is resolved from that entry, in the order {@link UtxoBlockDiff#of} applies the
 * closure.
 */
final class W42Dev8ClosureCollateralFeeTest {

  private static final long SLOT = 698L;
  private static final byte[] PARENT_COLLATERAL = DijkstraSubTxWire.filled(32, 0x22);
  private static final long PARENT_COIN = 5_000_000L;
  private static final byte[] FUNDING = DijkstraSubTxWire.filled(32, 0x11);
  private static final long CREATED_COIN = 6_000_000L;
  private static final byte[] ADDRESS = DijkstraSubTxWire.enterpriseAddress();

  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  @Test
  void aCertifiedInvalidClosureRecordsTheFeeAndSigmaAccruesIt() {
    byte[] body = forfeiting(PARENT_COLLATERAL, 0);
    byte[] entry =
        TxEnvelope.blockInclusion(body, DijkstraSubTxWire.emptyWitnessSet(), null, false);
    byte[] txId = ConwayTx.txId(body);
    CollateralFeeRecorder.CoinLookup parent =
        input ->
            input.index() == 0 && java.util.Arrays.equals(input.txId(), PARENT_COLLATERAL)
                ? OptionalLong.of(PARENT_COIN)
                : OptionalLong.empty();

    armed(
        () -> {
          try (CollateralFeeStore store = CollateralFeeStore.inMemory()) {
            LedgerPoint point = point();
            recorder(store, parent).applyCertifiedBlock(point, emptyRankingBlock(), List.of(entry));

            assertEquals(
                PARENT_COIN,
                store.fee(point.hash(), txId).orElse(-1L),
                "the certified is_valid=false closure entry records collAdaBalance");

            LedgerStateTracker sigma = sigma(store);
            sigma.applyCertifiedBlock(point, emptyRankingBlock(), List.of(entry));
            assertEquals(PARENT_COIN, sigma.ledgerState().pots().orElseThrow().fees());
            assertEquals(0L, sigma.sigmaFoldCensus().partial(), "no quarantine");
            assertTrue(sigma.sigmaFoldCensus().clean());
            assertTrue(sigma.sigmaDependentStateReady());
          }
        });
  }

  @Test
  void aCollateralInputFromAnEarlierClosureEntryIsResolvedFromThatEntry() {
    byte[] created = DijkstraSubTxWire.txOut(ADDRESS, CREATED_COIN);
    byte[] firstBody =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(FUNDING, 0),
                1, DijkstraSubTxWire.outputs(created),
                2, fee(0)));
    byte[] secondBody = forfeiting(ConwayTx.txId(firstBody), 0);
    byte[] first =
        TxEnvelope.blockInclusion(firstBody, DijkstraSubTxWire.emptyWitnessSet(), null, true);
    byte[] second =
        TxEnvelope.blockInclusion(secondBody, DijkstraSubTxWire.emptyWitnessSet(), null, false);
    byte[] txId = ConwayTx.txId(secondBody);
    // The parent UTxO does not hold the collateral. Only the earlier closure output does.
    CollateralFeeRecorder.CoinLookup parent = input -> OptionalLong.empty();

    armed(
        () -> {
          try (CollateralFeeStore store = CollateralFeeStore.inMemory()) {
            LedgerPoint point = point();
            recorder(store, parent)
                .applyCertifiedBlock(point, emptyRankingBlock(), List.of(first, second));

            assertEquals(
                CREATED_COIN,
                store.fee(point.hash(), txId).orElse(-1L),
                "collateral created by the earlier closure entry");

            LedgerState state = new LedgerState();
            state.seedPots(new Pots(0, 0, 0));
            state.seedUtxo(new Transaction.Input(FUNDING, 0), ADDRESS, CREATED_COIN + 1);
            LedgerStateTracker sigma = new LedgerStateTracker(state);
            sigma.setCollateralFeeSource(CollateralFeeSource.of(store));
            sigma.applyCertifiedBlock(point, emptyRankingBlock(), List.of(first, second));
            assertEquals(CREATED_COIN, sigma.ledgerState().pots().orElseThrow().fees());
            assertEquals(0L, sigma.sigmaFoldCensus().partial(), "no quarantine");
            assertTrue(sigma.sigmaDependentStateReady());
          }
        });
  }

  private static void armed(Runnable apply) {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    try {
      apply.run();
    } finally {
      System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
      LeiosPrototype.resetForTesting();
    }
  }

  private static CollateralFeeRecorder recorder(
      CollateralFeeStore store, CollateralFeeRecorder.CoinLookup parent) {
    return new CollateralFeeRecorder(new AcceptingSink(), parent, store);
  }

  private static LedgerStateTracker sigma(CollateralFeeStore store) {
    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0, 0, 0));
    state.seedUtxo(new Transaction.Input(PARENT_COLLATERAL, 0), ADDRESS, PARENT_COIN);
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    tracker.setCollateralFeeSource(CollateralFeeSource.of(store));
    return tracker;
  }

  /** {@code {0: [dummy], 1: [], 2: 0, 13: [collateral]}}. */
  private static byte[] forfeiting(byte[] collateralTx, long index) {
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(DijkstraSubTxWire.filled(32, 0x7F), 0),
            1, DijkstraSubTxWire.outputs(),
            2, fee(0),
            13, DijkstraSubTxWire.inputSet(collateralTx, index)));
  }

  private static byte[] fee(long coin) {
    return new CborWriter().writeUInt(coin).toByteArray();
  }

  private static byte[] emptyRankingBlock() {
    return DijkstraSubTxWire.dijkstraRankingBlock(SLOT, List.of());
  }

  private static LedgerPoint point() {
    return new LedgerPoint(SLOT, Blake2b.hash256(new byte[] {(byte) SLOT}));
  }

  private static final class AcceptingSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
