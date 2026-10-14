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
package com.zw3rk.bean.node.replay;

import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.enterpriseAddress;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.filled;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.parentBody;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.plainBody;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.segregatedBlock;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.subBody;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.subTransaction;
import static com.zw3rk.bean.node.replay.DijkstraHierarchyBlocks.txOut;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>P29</b>): the era-agnostic UTxO projection folds every level of a Dijkstra
 * {@code sub_transactions} hierarchy, in either Dijkstra block-body shape.
 *
 * <p>The Haskell rule, cardano-ledger {@code a8202cd7f3}: LEDGER runs the sub levels first ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Ledger.hs:396-402}), and SUBUTXO applies
 * {@code updateUTxOAndInstantStake} to a sub level's own body when the top transaction is phase-2
 * valid and leaves the UTxO as it is when it is not ({@code Rules/SubUtxo.hs:258-265}): the level's
 * inputs are spent and its outputs are created under the id of its own body ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxo.hs:620-625}, {@code txouts} at {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:151-157}). An invalid parent moves only
 * its own collateral. The Leios testnet's {@code d93c6546} is the same ({@code
 * SubUtxo.hs:258-265}); the relays' {@code cardano-ledger-conway-1.22.1.0} has a stub SUBUTXO
 * ({@code SubUtxo.hs:168-170}, {@code pure state}) in an era it does not run, and the owner's
 * ruling for the Dijkstra era is {@code d93c6546}. bean's production fold applies the rule through
 * {@code TxLevelProjection} ({@code consensus.utxo.UtxoBlockDiff#applyLevels}).
 *
 * <p>The defect: {@link UtxoProjection#applyBlock} spent only key 0 and created only key 1 of each
 * body, so a sub level's inputs stayed and its outputs never appeared; and it split a CIP-176
 * non-segregated {@code block_body} as a list of transaction bodies, which does not decode.
 *
 * <p>Each test starts from a UTxO holding {@code (funding, 0..2)} and folds a block whose one
 * transaction is a hierarchy: the parent spends {@code (funding, 0)}, its sub level {@code
 * (funding, 1)}, and {@code (funding, 2)} is the parent's collateral.
 */
final class Regression_p29_projection_folds_every_dijkstra_level {

  private static final byte[] ADDRESS = enterpriseAddress();
  private static final byte[] FUNDING_ID = filled(32, 0xF1);

  private static final byte[] SUB_OUT = txOut(ADDRESS, 4_000_000L);
  private static final byte[] SUB = subBody(FUNDING_ID, 1, SUB_OUT);
  private static final byte[] SUB_ID = Blake2b.hash256(SUB);

  private static final byte[] PARENT_OUT = txOut(ADDRESS, 2_800_000L);
  private static final byte[] COLLATERAL_RETURN = txOut(ADDRESS, 4_500_000L);
  private static final byte[] PARENT =
      parentBody(
          FUNDING_ID,
          0,
          PARENT_OUT,
          200_000L,
          FUNDING_ID,
          2,
          COLLATERAL_RETURN,
          List.of(subTransaction(SUB)));
  private static final byte[] PARENT_ID = Blake2b.hash256(PARENT);

  private static final List<BiFunction<List<byte[]>, Set<Integer>, byte[]>> SHAPES =
      List.of(
          DijkstraHierarchyBlocks::segregatedBlock, DijkstraHierarchyBlocks::nonSegregatedBlock);

  private static Transaction.Input in(byte[] txId, int index) {
    return new Transaction.Input(txId, index);
  }

  /** The UTxO after folding the hierarchy, valid or not, in {@code shape}. */
  private static Map<Transaction.Input, byte[]> folded(
      BiFunction<List<byte[]>, Set<Integer>, byte[]> shape, boolean valid) {
    Map<Transaction.Input, byte[]> utxo = new LinkedHashMap<>();
    for (int index = 0; index < 3; index++) {
      utxo.put(in(FUNDING_ID, index), new byte[] {(byte) index});
    }
    UtxoProjection.applyBlock(
        utxo, SegwitBlock.decode(shape.apply(List.of(PARENT), valid ? Set.of() : Set.of(0))));
    return utxo;
  }

  // ---- fails before the fix --------------------------------------------------------------------

  /** A valid hierarchy spends and creates at both levels, each under its own body's id. */
  @Test
  void aValidHierarchyIsFoldedAtEveryLevel() {
    for (BiFunction<List<byte[]>, Set<Integer>, byte[]> shape : SHAPES) {
      Map<Transaction.Input, byte[]> utxo = folded(shape, true);

      assertFalse(utxo.containsKey(in(FUNDING_ID, 0)), "the parent level's input is spent");
      assertFalse(utxo.containsKey(in(FUNDING_ID, 1)), "the sub level's input is spent");
      assertTrue(utxo.containsKey(in(FUNDING_ID, 2)), "the unused collateral stays");
      assertArrayEquals(PARENT_OUT, utxo.get(in(PARENT_ID, 0)), "the parent's output");
      assertArrayEquals(SUB_OUT, utxo.get(in(SUB_ID, 0)), "the sub level's output, at its own id");
      assertFalse(utxo.containsKey(in(PARENT_ID, 1)), "and never at the parent's id");
      assertEquals(3, utxo.size());
    }
  }

  /** An invalid hierarchy moves only the parent's collateral, at no level its inputs or outputs. */
  @Test
  void anInvalidHierarchyMovesOnlyTheParentsCollateral() {
    for (BiFunction<List<byte[]>, Set<Integer>, byte[]> shape : SHAPES) {
      Map<Transaction.Input, byte[]> utxo = folded(shape, false);

      assertFalse(utxo.containsKey(in(FUNDING_ID, 2)), "the parent's collateral is consumed");
      assertTrue(utxo.containsKey(in(FUNDING_ID, 0)), "the parent level's input is not spent");
      assertTrue(utxo.containsKey(in(FUNDING_ID, 1)), "the sub level's input is not spent");
      assertArrayEquals(
          COLLATERAL_RETURN, utxo.get(in(PARENT_ID, 1)), "the return, at index #outputs");
      assertFalse(utxo.containsKey(in(PARENT_ID, 0)), "the parent's output is not created");
      assertFalse(utxo.containsKey(in(SUB_ID, 0)), "the sub level's output is not created");
      assertEquals(3, utxo.size());
    }
  }

  // ---- the valid neighbour ---------------------------------------------------------------------

  /** A Dijkstra transaction without sub-transactions is folded as before. */
  @Test
  void aPlainDijkstraTransactionIsFoldedAsBefore() {
    byte[] body = plainBody(FUNDING_ID, 200_000L, PARENT_OUT, SUB_OUT);
    Map<Transaction.Input, byte[]> utxo = new LinkedHashMap<>();
    utxo.put(in(FUNDING_ID, 0), new byte[] {0});

    UtxoProjection.applyBlock(utxo, SegwitBlock.decode(segregatedBlock(List.of(body), Set.of())));

    byte[] id = Blake2b.hash256(body);
    assertFalse(utxo.containsKey(in(FUNDING_ID, 0)));
    assertArrayEquals(PARENT_OUT, utxo.get(in(id, 0)));
    assertArrayEquals(SUB_OUT, utxo.get(in(id, 1)));
    assertEquals(2, utxo.size());
  }
}
