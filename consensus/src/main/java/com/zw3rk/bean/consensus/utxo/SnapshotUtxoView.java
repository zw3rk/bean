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

/**
 * The N2C read surface of the node's live UTxO: {@code GetUTxOByTxIn} / {@code GetUTxOByAddress},
 * each returning the {@code { [txid, ix] => txOut }} CBOR map a {@code cardano-cli} expects. The
 * off-heap engine-backed {@link SnapshotUtxoLsm} implements it (the proven heap overlay was retired
 * after a broad equivalence gate), so node-query and composition-root code stay decoupled from the
 * storage engine behind this interface.
 */
public interface SnapshotUtxoView {

  /** {@code GetUTxOByTxIn}: the outputs at the queried inputs ({@code Set TxIn}). */
  byte[] byTxIn(byte[] txInSetCbor);

  /**
   * {@code GetUTxOByAddress}: the outputs paying any of the queried addresses ({@code Set Addr}).
   */
  byte[] byAddress(byte[] addressSetCbor);

  /**
   * As {@link #byAddress(byte[])} for a client that may go away while the query waits: an
   * implementation may drop the query without doing its work once {@code clientOpen} reports false
   * (and fail it). {@code clientOpen} must be cheap and non-blocking; {@code null} means "always
   * open". The default ignores it.
   */
  default byte[] byAddress(byte[] addressSetCbor, java.util.function.BooleanSupplier clientOpen) {
    return byAddress(addressSetCbor);
  }

  /**
   * {@code GetUTxOWhole}: the entire live UTxO, or {@code null} for an empty map (WS82). A default
   * so every existing implementer keeps compiling unchanged; {@link SnapshotUtxoLsm} is the only
   * source that can answer this without loading the whole UTxO into memory (it streams the off-heap
   * base against the small overlay/volatile layers), so it is the only override.
   */
  default byte[] wholeCbor() {
    return null;
  }

  /**
   * One live UTxO entry, in TXIN order. {@code value} is the stored Conway TxOut CBOR; the
   * {@code ix} is narrowed to the upstream Word16 by the caller (entries beyond it refuse).
   */
  @FunctionalInterface
  interface LiveEntryVisitor {
    void entry(byte[] txId, long ix, byte[] conwayTxOutCbor);
  }

  /**
   * DEBUG-EPOCHSTATE (tag 8): stream every live entry in TXIN order ({@code Ord TxIn}: txId
   * unsigned, then ix numeric — the merge {@link SnapshotUtxoLsm} already serves), including
   * resurfaced overlay/volatile creates and excluding spends. A default that refuses, so every
   * existing implementer keeps compiling unchanged; {@link SnapshotUtxoLsm} is the only override.
   * The visitor's exception aborts the scan (a pack failure refuses the query, never a partial
   * map).
   */
  default void scanLiveEntries(LiveEntryVisitor visitor) {
    throw new UnsupportedOperationException("live UTxO entry scan not supported");
  }
}
