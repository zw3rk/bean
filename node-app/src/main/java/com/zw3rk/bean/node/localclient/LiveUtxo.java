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

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.node.BlockSink;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.util.Map;

/**
 * The node's live UTxO: the snapshot's UTxO kept current by the blocks the node follows. The sole
 * implementation is {@link SnapshotUtxoLsm} (ADR-0022): the off-heap {@code RawUtxoStore} base plus
 * an {@code LsmUtxoStore} overlay whose memtable is flushed to disk, so the heap stays bounded to
 * the volatile window however long the node runs. (The proven on-heap-overlay {@code SnapshotUtxo}
 * was retired once the off-heap path passed the byte-exact epoch soak + the broad equivalence
 * gate.)
 *
 * <p>It is a {@link BlockSink} (the follow loop applies/rolls back blocks), a {@link
 * SnapshotUtxoView} (N2C {@code GetUTxOByTxIn}/{@code ByAddress}), a validation source ({@link
 * #liveView} for the mempool + block validator) and a stake-seed source ({@link
 * #forEachLiveOutput}, a one-time startup scan).
 */
public interface LiveUtxo extends BlockSink, SnapshotUtxoView {

  /**
   * Visits a live output's input, raw CIP-19 address bytes and ada coin (for seeding aggregates).
   */
  @FunctionalInterface
  interface LiveOutputVisitor {
    void visit(Transaction.Input input, byte[] address, long coin);
  }

  /**
   * A lookup-only {@code TxIn -> TxOut} view for submit/block validation — {@code get}/{@code
   * containsKey} only; enumeration is unsupported. The submit view must not diverge from the query
   * view, so both resolve overlay-over-base identically.
   */
  Map<Transaction.Input, UtxoEntry> liveView();

  /** Visit every currently-unspent output (one-time startup seed of a derived aggregate). */
  void forEachLiveOutput(LiveOutputVisitor visitor);

  /** The chain point the live overlay is current at (advances on every applied block). */
  LedgerPoint currentPoint();

  /** Attach the off-heap snapshot base (no-op where the base is injected at construction). */
  void attachBaseStore(RawUtxoStore base);

  /** Checkpoint the overlay to disk now (call on shutdown). */
  void persist();

  /**
   * Discard post-snapshot state and rebuild from {@code base} (a resume that cannot be aligned).
   */
  void reset(LedgerPoint base);
}
