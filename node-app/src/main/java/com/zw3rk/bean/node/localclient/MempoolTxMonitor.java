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
 * <p><b>The era arm is the mempool's era (issue#1; first A-MED-25a).</b> It is not hardcoded to
 * Conway: a Dijkstra mempool serves {@code [7, …]} ({@link Mempool#tipEraIndex}). {@code HasTx} is
 * answered by byte-comparing the served {@code GenTxId} with the one the client sends, so a
 * Dijkstra transaction labelled {@code [6, txid]} never matched the {@code [7, txid]} a Dijkstra
 * {@code cardano-cli} sends: {@code query tx-mempool tx-exists} answered <b>false</b> for a
 * transaction the node genuinely held on magic-164, and {@code NextTx} streamed era-mislabelled
 * GenTxs. A-MED-25a took the arm from each transaction's stored shape ({@link GenTx#eraIndexOf});
 * issue#1 takes it from the mempool, as upstream does, because a historical-era transaction matched
 * to a Conway tip can have the 3-element shape. A probe naming the tx's source era misses, as
 * upstream's era-tagged {@code Set.member} misses it ({@code Mempool/Impl/Common.hs:681} at {@code
 * 817363d62}).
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
    // issue#1: the era arm is the MEMPOOL's era, as upstream's: its mempool holds every
    // transaction in the ledger's era (applyHelper injects the validated tx at the ledger's index,
    // ouroboros-consensus 0ce94ef21 HardFork/Combinator/Mempool.hs:523), and serves it so. It was
    // the stored shape (GenTx.eraIndexOf: 3 elements = Dijkstra in a --leios process), which
    // served a matched Shelley-family tx (3 elements) held on a Conway tip as [7, …]. The GenTx
    // and its GenTxId carry the same index, or HasTx cannot byte-match the client's id.
    int eraIndex = mempool.tipEraIndex();
    for (Mempool.Tx tx : txs) {
      tx.standaloneCbor()
          .ifPresent(
              cbor -> {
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
