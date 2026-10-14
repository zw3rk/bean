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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The Dijkstra implementation of {@link TxLevelProjection} — the object {@code node-app} arms so
 * that {@code consensus}, which may not depend on this module (both are ADR-0009 layer 4), folds a
 * {@code sub_transactions} hierarchy level by level.
 *
 * <p><b>Confined by construction.</b> {@link #isHierarchy} is {@code true} only for a top-level
 * body that actually carries key 23, so every other transaction — Conway, pre-Conway, and a
 * Dijkstra body without sub-transactions — takes the caller's existing single-level path unchanged.
 * That is deliberate and load-bearing: the Dijkstra decoder is <em>not</em> a drop-in replacement
 * for the Conway one (it rejects certificate tags 0/1, which Conway and every pre-Dijkstra chain
 * block accept), so routing bodies through it that do not need it would refuse history. The
 * hierarchy case is the only case this projection claims.
 *
 * <p>Stateless and thread-safe; {@link #INSTANCE} is the only instance anything should hold.
 *
 * @see DijkstraLedgerValidator#conwayLevels(DijkstraTx.DecodedTransaction)
 */
public final class DijkstraTxLevels implements TxLevelProjection {

  /** The single instance. */
  public static final DijkstraTxLevels INSTANCE = new DijkstraTxLevels();

  private DijkstraTxLevels() {}

  /** True exactly for a top-level {@code transaction_body} carrying {@code sub_transactions}. */
  @Override
  public boolean isHierarchy(byte[] rawBody) {
    return DijkstraTx.hasSubTransactions(rawBody);
  }

  /**
   * Sub levels first in wire order, then the parent — {@link
   * DijkstraLedgerValidator#conwayLevels(byte[], DijkstraTransaction)}.
   *
   * <p>The body is decoded with the Dijkstra decoder under this process's armed {@code
   * LeiosPrototype}, which is what makes the sub-transaction set, its distinctness rule and the
   * level-aware key sets available at all. A body this decoder refuses, or a hierarchy bean will
   * not fold (a sub-level withdrawal, or sub-level certificates/governance — see {@code
   * conwayLevels}), throws, and the caller counts it exactly as it counts a body it cannot decode.
   */
  @Override
  public List<TxLevel> levelsOf(byte[] rawBody) {
    return DijkstraLedgerValidator.conwayLevels(rawBody, DijkstraTx.decodeBody(rawBody));
  }

  /**
   * The Dijkstra decoder's verdict on a block transaction the Conway decoder refused: the whole
   * transaction as {@code decodeDijkstraTopTxInBlock} reads it (cardano-ledger {@code a8202cd7f3},
   * {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:167-173}, each transaction of a
   * block body through it, {@code Dijkstra/BlockBody/Internal.hs:198-201}), as far as bean's
   * Dijkstra decoder goes.
   *
   * <p>The body is decoded at the top level under this process's armed {@code LeiosPrototype}, and
   * every field {@link DijkstraTransaction} keeps raw is decoded too: the guards (key 14), the
   * sub-transactions (key 23: each sub body at the sub level, each sub witness set), and keys 24 to
   * 27. Then the witness set is typed ({@link DijkstraTx#typeWitnessSet}); a witness set that
   * carries a Dijkstra novelty the typed decoder defers is read by {@link
   * DijkstraWitnessSet#requireFixedSizes}. The first refusal propagates, and {@code
   * ConwayBlockBody} refuses the block with it.
   *
   * <p>Decode only. A hierarchy {@link #levelsOf} will not fold (a sub-level withdrawal, sub-level
   * certificates or governance) decodes, so it returns normally here and the fold sites count it.
   * The auxiliary data is not read here: the transaction-part walk has typed it by the time a body
   * reaches this method ({@code TxPartGrammar}).
   */
  @Override
  public void requireEraDecodes(
      byte[] rawBody, byte[] rawWitnessSet, RuntimeException conwayRefusal) {
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody);
    decodeRawFields(body);
    // Each sub-transaction: its body at the sub level and its witness set (SubTransaction), then
    // the fields its body keeps raw.
    body.subTransactionsDecoded()
        .ifPresent(subs -> subs.forEach(sub -> decodeRawFields(sub.body())));
    DijkstraTx.typeWitnessSet(rawWitnessSet);
  }

  /**
   * One level of a transaction with its sub-transaction index: empty for the top-level transaction,
   * {@code i} for the sub-transaction at position {@code i} of {@code sub_transactions} (and that
   * sub-transaction, with its witness set).
   */
  public record IndexedLevel(
      DijkstraTransaction body, OptionalLong subTxIx, Optional<SubTransaction> subTransaction) {}

  /**
   * The levels of a top-level body with their index, sub levels first in wire order and then the
   * parent ({@link #levelsOf}'s order). The index is what the Plutus V4 {@code TxInfo} threads as
   * {@code txInfoSubTxIx}: cardano-ledger {@code 505fa722} numbers the sub-transactions {@code
   * zipWith … [TxIx 0 ..] (toList (txBody ^. subTransactionsTxBodyL))} ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra.hs:134-139}, the {@code OMap} in wire order) and
   * gives each its {@code LedgerSubTxInfo txIx}; the top level is {@code LedgerTopTxInfo}, {@code
   * Nothing} ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:615-618}). A body
   * without sub-transactions is one level, the top.
   */
  public static List<IndexedLevel> indexedLevels(DijkstraTransaction top) {
    List<IndexedLevel> levels = new ArrayList<>();
    List<SubTransaction> subs = top.subTransactionsDecoded().orElse(List.of());
    for (int i = 0; i < subs.size(); i++) {
      levels.add(
          new IndexedLevel(subs.get(i).body(), OptionalLong.of(i), Optional.of(subs.get(i))));
    }
    levels.add(new IndexedLevel(top, OptionalLong.empty(), Optional.empty()));
    return levels;
  }

  /** Decode the Dijkstra-only fields a {@link DijkstraTransaction} keeps as raw CBOR. */
  private static void decodeRawFields(DijkstraTransaction body) {
    body.guardsDecoded();
    body.requiredTopLevelGuardsDecoded();
    body.directDepositsDecoded();
    body.accountBalanceIntervalsDecoded();
    body.startingAccountBalanceIntervalsDecoded();
  }

  @Override
  public String toString() {
    return "DijkstraTxLevels";
  }
}
