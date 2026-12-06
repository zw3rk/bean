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
package com.zw3rk.bean.consensus.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The σ fold of a W42 closure entry matches the ranking-block collateral path. {@code is_valid =
 * false} consumes collateral and does not apply the stake certificate. A 3-element entry throws and
 * the block frame rolls back. Below W42 that 3-element entry is still a valid mempool transaction.
 */
final class W42EbClosureStakeFoldTest {

  private static final long SLOT = 100L;
  private static final byte[] REGULAR_IN = DijkstraSubTxWire.filled(32, 0x11);
  private static final byte[] COLL_IN = DijkstraSubTxWire.filled(32, 0x22);
  private static final byte[] REGULAR_ADDRESS = DijkstraSubTxWire.baseAddress(0x31, 0x41);
  private static final byte[] COLL_ADDRESS = DijkstraSubTxWire.baseAddress(0x32, 0x42);
  private static final byte[] OUTPUT_ADDRESS = DijkstraSubTxWire.baseAddress(0x33, 0x43);
  private static final byte[] RETURN_ADDRESS = DijkstraSubTxWire.baseAddress(0x34, 0x44);
  private static final byte[] CERT_KEY = DijkstraSubTxWire.filled(28, 0x55);
  private static final Credential REGULAR_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x41));
  private static final Credential COLL_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x42));
  private static final Credential OUTPUT_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x43));
  private static final Credential RETURN_STAKE =
      Credential.keyHash(DijkstraSubTxWire.stakeKeyHash(0x44));
  private static final Credential CERT = Credential.keyHash(CERT_KEY);
  private static final long REGULAR_COIN = 1_000_000L;
  private static final long COLL_COIN = 800_000L;
  private static final long OUTPUT_COIN = 900_000L;
  private static final long RETURN_COIN = 50_000L;

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  @Test
  void invalidClosureMatchesTheRankingBlockAndSkipsTheCertificate() {
    LedgerState ranking = seeded();
    new LedgerStateTracker(ranking)
        .applyBlock(
            point(),
            DijkstraSubTxWire.dijkstraRankingBlock(
                SLOT, DijkstraSubTxWire.ISSUER_VKEY, List.of(body()), List.of(0)));

    LedgerState closure = seeded();
    armed(
        () ->
            new LedgerStateTracker(closure)
                .applyBlock(point(), emptyRankingBlock(), List.of(blockTx(false))));

    assertEquals(ranking.incrementalStakeIndex(), closure.incrementalStakeIndex());
    assertFalse(ranking.isRegistered(CERT));
    assertFalse(closure.isRegistered(CERT));
    assertEquals(REGULAR_COIN, closure.utxoStakeOf(REGULAR_STAKE));
    assertEquals(0L, closure.utxoStakeOf(COLL_STAKE));
    assertEquals(0L, closure.utxoStakeOf(OUTPUT_STAKE));
    assertEquals(RETURN_COIN, closure.utxoStakeOf(RETURN_STAKE));
  }

  @Test
  void validClosureMatchesTheRankingBlockAndAppliesTheCertificate() {
    LedgerState ranking = seeded();
    new LedgerStateTracker(ranking)
        .applyBlock(point(), DijkstraSubTxWire.dijkstraRankingBlock(SLOT, List.of(body())));

    LedgerState closure = seeded();
    armed(
        () ->
            new LedgerStateTracker(closure)
                .applyBlock(point(), emptyRankingBlock(), List.of(blockTx(true))));

    assertEquals(ranking.incrementalStakeIndex(), closure.incrementalStakeIndex());
    assertTrue(ranking.isRegistered(CERT));
    assertTrue(closure.isRegistered(CERT));
    assertEquals(0L, closure.utxoStakeOf(REGULAR_STAKE));
    assertEquals(COLL_COIN, closure.utxoStakeOf(COLL_STAKE));
    assertEquals(OUTPUT_COIN, closure.utxoStakeOf(OUTPUT_STAKE));
    assertEquals(0L, closure.utxoStakeOf(RETURN_STAKE));
  }

  @Test
  void aThreeElementEntryRollsTheBlockBackUnderW42() {
    LedgerState state = seeded();
    Map<Transaction.Input, IncrementalStake.StakeRef> before =
        new HashMap<>(state.incrementalStakeIndex());
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    assertThrows(
        IllegalStateException.class,
        () ->
            armed(
                () ->
                    tracker.applyBlock(
                        point(),
                        emptyRankingBlock(),
                        List.of(
                            TxEnvelope.dijkstra(
                                body(), DijkstraSubTxWire.emptyWitnessSet(), null)))));
    assertEquals(before, state.incrementalStakeIndex());
    assertFalse(state.isRegistered(CERT));
  }

  /** AD151 (-): a certified closure carrying a non-block_transaction entry is counted, not thrown. */
  @Test
  void aCertifiedThreeElementEntryIsCountedAndNeverRefusedUnderW42() {
    LedgerState state = seeded();
    Map<Transaction.Input, IncrementalStake.StakeRef> before =
        new HashMap<>(state.incrementalStakeIndex());
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    armed(
        () ->
            tracker.applyCertifiedBlock(
                point(),
                emptyRankingBlock(),
                List.of(TxEnvelope.dijkstra(body(), DijkstraSubTxWire.emptyWitnessSet(), null))));
    assertEquals(1L, state.sigmaFoldCensus().dropped(), "the unfoldable entry is in the census");
    assertEquals(before, state.incrementalStakeIndex());
    assertFalse(state.isRegistered(CERT));
  }

  /** AD151 (+): a well-formed certified closure still folds and leaves the census clean. */
  @Test
  void aCertifiedBlockTransactionStillFoldsUnderW42() {
    LedgerState state = seeded();
    LedgerStateTracker tracker = new LedgerStateTracker(state);
    armed(
        () ->
            tracker.applyCertifiedBlock(
                point(), emptyRankingBlock(), List.of(blockTx(true))));
    assertEquals(0L, state.sigmaFoldCensus().dropped());
    assertTrue(state.isRegistered(CERT));
  }

  @Test
  void aThreeElementEntryStillFoldsBelowW42() {
    LedgerState state = seeded();
    new LedgerStateTracker(state)
        .applyBlock(
            point(),
            emptyRankingBlock(),
            List.of(TxEnvelope.dijkstra(body(), DijkstraSubTxWire.emptyWitnessSet(), null)));
    assertTrue(state.isRegistered(CERT));
    assertEquals(0L, state.utxoStakeOf(REGULAR_STAKE));
    assertEquals(OUTPUT_COIN, state.utxoStakeOf(OUTPUT_STAKE));
    assertEquals(COLL_COIN, state.utxoStakeOf(COLL_STAKE));
  }

  private static void armed(Runnable apply) {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try {
      apply.run();
    } finally {
      LeiosPrototype.resetForTesting();
    }
  }

  private static byte[] body() {
    return DijkstraSubTxWire.body(
        Map.of(
            0, DijkstraSubTxWire.inputSet(REGULAR_IN, 0),
            1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(OUTPUT_ADDRESS, OUTPUT_COIN)),
            2, new CborWriter().writeUInt(0).toByteArray(),
            4, DijkstraSubTxWire.stakeRegistrationCerts(CERT_KEY, 2_000_000),
            13, DijkstraSubTxWire.inputSet(COLL_IN, 0),
            16, DijkstraSubTxWire.txOut(RETURN_ADDRESS, RETURN_COIN)));
  }

  private static byte[] blockTx(boolean valid) {
    return TxEnvelope.blockInclusion(body(), DijkstraSubTxWire.emptyWitnessSet(), null, valid);
  }

  private static byte[] emptyRankingBlock() {
    return DijkstraSubTxWire.dijkstraRankingBlock(SLOT, List.of());
  }

  private static LedgerState seeded() {
    LedgerState state = new LedgerState();
    state.seedPots(new Pots(0, 0, 0));
    state.seedUtxo(new Transaction.Input(REGULAR_IN, 0), REGULAR_ADDRESS, REGULAR_COIN);
    state.seedUtxo(new Transaction.Input(COLL_IN, 0), COLL_ADDRESS, COLL_COIN);
    return state;
  }

  private static LedgerPoint point() {
    return new LedgerPoint(SLOT, Blake2b.hash256(new byte[] {(byte) SLOT}));
  }
}
