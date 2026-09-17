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
import java.util.List;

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

  @Override
  public String toString() {
    return "DijkstraTxLevels";
  }
}
