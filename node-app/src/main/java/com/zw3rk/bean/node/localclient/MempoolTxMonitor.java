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

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorHandler;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorMessage;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * Backs LocalTxMonitor with the node's {@link Mempool}, so {@code cardano-cli query tx-mempool}
 * (info / next-tx / tx-exists) sees our mempool. A snapshot reports the held transactions as
 * HardFork GenTx ({@code [eraIndex, #6.24(tx)]}) and their GenTxIds ({@code [eraIndex,
 * txidBytes]}), plus the byte capacity and used bytes.
 *
 * <p><b>The era arm is per transaction (A-MED-25a).</b> It is derived from each held transaction's
 * own stored shape ({@link GenTx#eraIndexOf}), not hardcoded to Conway. {@code HasTx} is answered
 * by byte-comparing the served {@code GenTxId} with the one the client sends, so a Dijkstra
 * transaction labelled {@code [6, txid]} never matched the {@code [7, txid]} a Dijkstra {@code
 * cardano-cli} sends: {@code query tx-mempool tx-exists} answered <b>false</b> for a transaction
 * the node genuinely held on magic-164 (the mempool admits it — {@code GenTx.extractStandaloneTx}
 * accepts any era index), and {@code NextTx} streamed era-mislabelled GenTxs.
 */
public final class MempoolTxMonitor implements LocalTxMonitorHandler {

  private static final System.Logger LOG = System.getLogger(MempoolTxMonitor.class.getName());

  // LF-7 (#186): shares the mempool trace toggle (-Dcardano.bean.mempool.trace=false to silence).
  // A LocalTxMonitor read is per `cardano-cli query tx-mempool` invocation — low volume.
  private static final boolean TRACE =
      !"false".equalsIgnoreCase(System.getProperty("cardano.bean.mempool.trace", "true"));

  private final Mempool mempool;

  public MempoolTxMonitor(Mempool mempool) {
    this.mempool = mempool;
  }

  /**
   * N2C32-1: index and probe by the canonical {@code [eraIndex, txId]} value ({@link
   * GenTx#normalizeGenTxId}), not by the raw probe bytes — a {@code cardano-cli} that spells a held
   * id with a non-minimal uint, a non-minimal array header or a chunked byte string then still
   * matches it.
   */
  @Override
  public ByteBuffer normalizeTxId(byte[] rawTxIdCbor) {
    return ByteBuffer.wrap(GenTx.normalizeGenTxId(rawTxIdCbor));
  }

  /**
   * PERF-DS-R2-04: block until the mempool snapshot differs from {@code previous} (or {@code
   * previous} is null), then return the fresh snapshot — but poll the cheap observation ({@link
   * Mempool#snapshotWithCapacity} reference + slot) every 10ms and only re-encode the held
   * transactions when the published {@code PrefixList} reference or the slot actually moved. An
   * unchanged mempool therefore costs no per-transaction clone/encode per poll, while the returned
   * {@link Snapshot} is identical (same content, same timing-visible behaviour) to the default
   * re-encoding poll.
   */
  @Override
  public Snapshot awaitSnapshot(Snapshot previous, java.util.function.BooleanSupplier cancelled)
      throws InterruptedException {
    Mempool.SnapshotWithCapacity prevRaw = mempool.snapshotWithCapacity();
    long prevSlot = mempool.currentSlot();
    Snapshot candidate = snapshotFrom(prevRaw, prevSlot);
    if (!Snapshot.isSameSnapshot(previous, candidate)) {
      return candidate;
    }
    while (true) {
      if (cancelled.getAsBoolean()) {
        // ZD83: the client disconnected; stop polling instead of spinning for the thread's life.
        throw new InterruptedException("LocalTxMonitor client went away while awaiting a change");
      }
      Thread.sleep(10);
      Mempool.SnapshotWithCapacity curRaw = mempool.snapshotWithCapacity();
      long curSlot = mempool.currentSlot();
      if (curSlot == prevSlot && curRaw.txs() == prevRaw.txs()) {
        continue; // same published PrefixList, same slot — nothing to re-encode
      }
      prevRaw = curRaw;
      prevSlot = curSlot;
      candidate = snapshotFrom(curRaw, curSlot);
      if (!Snapshot.isSameSnapshot(previous, candidate)) {
        return candidate;
      }
    }
  }

  @Override
  public Snapshot snapshot() {
    // NET5-2: the transaction list and the byte total come from one lock acquisition
    // (snapshotWithCapacity), so the snapshot pairs one mempool state instead of straddling an
    // admission between two acquisitions.
    Mempool.SnapshotWithCapacity captured = mempool.snapshotWithCapacity();
    return snapshotFrom(captured, mempool.currentSlot());
  }

  /**
   * Materialize a {@link Snapshot} from one already-captured mempool observation and its slot, so
   * both {@link #snapshot()} and {@link #awaitSnapshot} encode the same point in time.
   */
  private Snapshot snapshotFrom(Mempool.SnapshotWithCapacity captured, long currentSlot) {
    List<Mempool.Tx> txs = captured.txs();
    List<byte[]> genTxs = new ArrayList<>(txs.size());
    List<byte[]> genTxIds = new ArrayList<>(txs.size());
    for (Mempool.Tx tx : txs) {
      tx.standaloneCbor()
          .ifPresent(
              cbor -> {
                // The era arm of THIS transaction, from the shape the mempool stored (Conway's
                // 4-element form vs Dijkstra's 3-element one) — the GenTx and its GenTxId must
                // carry
                // the same index or HasTx cannot byte-match the client's id.
                int eraIndex = GenTx.eraIndexOf(cbor);
                genTxs.add(GenTx.wrapInCbor(eraIndex, cbor));
                genTxIds.add(GenTx.genTxId(eraIndex, tx.transaction().txId()));
              });
    }
    // Report the followed tip slot as the acquire slot (POOL-8), matching a synced node; -1 (no tip
    // known yet) is reported as origin (0).
    long slot = Math.max(0L, currentSlot);
    if (TRACE) {
      // LF-7 (#186): pin whether LocalTxMonitor (query tx-mempool) sees the mempool. `held` is the
      // mempool's own count; `visible` is what we report (a validation-only tx with no standalone
      // bytes is skipped) — a mismatch would explain "numberOfTxs=0" despite a held tx.
      // NET-12: DEBUG, not WARNING — this fires on EVERY Acquire, so a local client polling
      // `query tx-mempool` turned it into an unthrottled WARNING stream. Still available with
      // the trace flag when diagnosing a visibility mismatch.
      LOG.log(
          System.Logger.Level.DEBUG,
          "[mempool-monitor] query tx-mempool read: held="
              + txs.size()
              + " visible="
              + genTxs.size());
    }
    // WS87: GetMeasures' multi-dimensional measures, over the SAME held-tx snapshot above (not a
    // second mempool.snapshot() call, so both answers describe one consistent point in time).
    // NET5-2: the transaction_bytes measure uses the byte total captured with that snapshot.
    List<LocalTxMonitorMessage.Measure> measures = new ArrayList<>(4);
    for (Mempool.MeasureAggregate m : mempool.measures(txs, captured.usedBytes())) {
      measures.add(new LocalTxMonitorMessage.Measure(m.name(), m.size(), m.capacity()));
    }
    return new Snapshot(
        slot, genTxs, genTxIds, mempool.capacityBytes(), captured.usedBytes(), measures);
  }
}
