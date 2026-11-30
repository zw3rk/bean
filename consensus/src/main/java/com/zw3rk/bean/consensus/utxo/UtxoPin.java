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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.LedgerHandle;

/**
 * HC21: the UTxO exactly at one chain point, held for as long as the owner keeps it open. {@link
 * #byTxIn}, both {@link #byAddress} forms and {@link #wholeCbor} answer the UTxO at {@link
 * #point()} with the bytes the live {@link SnapshotUtxoLsm} served while its head was at that point
 * — also after the chain has grown past it, rolled back below it, or settled it.
 *
 * <p>A read throws {@link UtxoPinInvalidatedException} once the store underneath was replaced in a
 * way the pin could not follow (a hard reset, a below-frontier restore); it never answers from the
 * replaced store. A read after {@link #close()} throws {@link IllegalStateException}.
 */
public interface UtxoPin extends SnapshotUtxoView, AutoCloseable {

  /** The point this pin answers at. */
  LedgerPoint point();

  /** The entries the pin's undo log holds now (0 once closed or invalidated). */
  long logEntries();

  /** An estimate of the heap those entries take, in bytes (0 once closed or invalidated). */
  long logBytes();

  /**
   * S3 (fold-l0): the pin's handle — the exact {@link LedgerHandle} view of {@link #point()},
   * re-anchored by the registry after every fold so it stays exact while the live chain moves on.
   * The view layer serves it as {@code LedgerView.utxo()}; a read after {@link #close()} throws
   * {@link IllegalStateException}, like every other read on a closed pin.
   */
  LedgerHandle handle();

  /** Release the pin and its undo log. Idempotent. */
  @Override
  void close();
}
