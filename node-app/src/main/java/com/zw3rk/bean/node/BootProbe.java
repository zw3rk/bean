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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotUtxoStores;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.storage.ChainDb;
import java.util.List;

/**
 * A snapshot of the components {@link FullNodeMain} has wired at the follow seam — the point after
 * all boot wiring is complete but before the (blocking, network) follow loop starts. Passed to
 * {@link BootHooks#onWired} so a test harness can drive the real boot sequence and assert the wired
 * state deterministically, with no real outbound sockets. Every field is a distinct type, so any
 * transposition at the construction site is a compile error — the seam cannot silently swap wiring.
 *
 * @param chainDb the opened chain store (immutable + volatile fragment)
 * @param mempool the configured mempool
 * @param ledgerStateTracker the live ledger-state tracker
 * @param snapshotUtxo the live UTxO overlay; {@code null} on a pure relay (no UTxO service)
 * @param peers the resolved initial follow set
 * @param target the resolved network target — {@link NetworkTarget#isPeerless peerless} with the
 *     genesis magic on a custom label with no {@code --target} (sole-producer devnet: nothing to
 *     follow, nothing to dial)
 * @param producerMode whether this boot forges (--producer)
 * @param blockValidator the phase-1/phase-2 block validator; {@code null} on the from-genesis path
 *     (the validators block is guarded by {@code snapshotStateBytes != null})
 * @param headerMonitor the Praos header monitor; {@code null} on the from-genesis path (same
 *     guard), or when the network has no known system start
 * @param stores the off-heap UTxO store pair (raw mmap base + durable LSM overlay) as the one
 *     closeable unit {@code StorageWiring.buildLiveUtxo} returned — never {@code null} (its
 *     members are null on a pure relay; {@code stores.snapshotUtxo()} is the same instance as
 *     {@link #snapshotUtxo}). Production never closes it mid-process (the LSM's single-writer
 *     directory lock is released at JVM exit, and the shutdown-hook steps close only the raw
 *     base), but a double-boot (resume-path) harness MUST close boot&nbsp;#1's stores before
 *     booting again over the same {@code --db-dir}: {@code LsmUtxoStore} refuses a second open
 *     while the lock is held (RCA a09faa6f), and {@code Stores.close()} is the production-ordered
 *     close (overlay + lock first, then the raw base)
 * @param fromGenesisRatifyMonitor the RATIFY monitor a from-genesis boot armed before its re-fold
 *     (it carries the enacted-updates and rollback sinks LedgerStage installed), or {@code null}
 * @param paramFollower the from-genesis mempool's parameter follower, or {@code null}
 */
public record BootProbe(
    ChainDb chainDb,
    Mempool mempool,
    LedgerStateTracker ledgerStateTracker,
    LiveUtxo snapshotUtxo,
    List<String> peers,
    NetworkTarget target,
    boolean producerMode,
    BlockValidator blockValidator,
    HeaderMonitor headerMonitor,
    SnapshotUtxoStores.Stores stores,
    RatifyMonitor fromGenesisRatifyMonitor,
    FromGenesisParamFollower paramFollower) {

  /**
   * Without the from-genesis governance pair (both {@code null}). {@code target} may be null when
   * the caller has no resolved network target.
   */
  public BootProbe(
      ChainDb chainDb,
      Mempool mempool,
      LedgerStateTracker ledgerStateTracker,
      LiveUtxo snapshotUtxo,
      List<String> peers,
      NetworkTarget target,
      boolean producerMode,
      BlockValidator blockValidator,
      HeaderMonitor headerMonitor,
      SnapshotUtxoStores.Stores stores) {
    this(
        chainDb,
        mempool,
        ledgerStateTracker,
        snapshotUtxo,
        peers,
        target,
        producerMode,
        blockValidator,
        headerMonitor,
        stores,
        null,
        null);
  }

  /** As above, with no resolved network target. */
  public BootProbe(
      ChainDb chainDb,
      Mempool mempool,
      LedgerStateTracker ledgerStateTracker,
      LiveUtxo snapshotUtxo,
      List<String> peers,
      boolean producerMode,
      BlockValidator blockValidator,
      HeaderMonitor headerMonitor,
      SnapshotUtxoStores.Stores stores) {
    this(
        chainDb,
        mempool,
        ledgerStateTracker,
        snapshotUtxo,
        peers,
        null,
        producerMode,
        blockValidator,
        headerMonitor,
        stores);
  }
}
