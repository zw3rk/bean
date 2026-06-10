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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.util.AbstractMap;
import java.util.Set;

/**
 * A read-only {@link java.util.Map} view of an off-heap {@link RawUtxoStore} as {@code (TxIn ->
 * UtxoEntry)}: a {@code get} binary-searches the mmap'd index and decodes the matched raw Conway
 * TxOut bytes to a {@link UtxoEntry} on demand ({@link ConwayTx#decodeTxOutEntry}). Nothing is held
 * on the heap, so this can be the immutable base of a {@code OverlayUtxoMap} for mempool/phase-1
 * validation without materialising the millions-strong snapshot UTxO — the M6a heap fix.
 *
 * <p>Mutation and iteration are unsupported: it is always an immutable base (the validator's
 * mutations live in the overlay), and iterating an off-heap store would defeat the purpose.
 */
public final class RawUtxoEntryView extends AbstractMap<Transaction.Input, UtxoEntry> {

  private final RawUtxoStore store;

  public RawUtxoEntryView(RawUtxoStore store) {
    this.store = store;
  }

  @Override
  public UtxoEntry get(Object key) {
    if (!(key instanceof Transaction.Input in)) {
      return null;
    }
    return store.get(in.txId(), in.index()).map(ConwayTx::decodeTxOutEntry).orElse(null);
  }

  @Override
  public boolean containsKey(Object key) {
    return key instanceof Transaction.Input in && store.contains(in.txId(), in.index());
  }

  @Override
  public int size() {
    long n = store.size();
    return n > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) n;
  }

  @Override
  public boolean isEmpty() {
    return store.size() == 0;
  }

  @Override
  public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
    throw new UnsupportedOperationException("RawUtxoEntryView is an off-heap base; not iterable");
  }
}
