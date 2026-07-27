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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.storage.LsmSortedStore;
import com.zw3rk.bean.index.storage.MergePolicy;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * The <b>on-disk, bounded-heap</b> variant of {@link AssetMetadataProjection} for the settled-chain
 * export ({@link CntDexExportMain} {@code --token-metadata}). Where the on-heap projection keeps
 * the whole {@code AssetId -> Cip25Record} map resident (fine for the rollback-aware live index,
 * fatal for a from-genesis mainnet fold of ~10M assets whose rich CIP-25 metadata - images, files,
 * attribute maps - pins the heap and GC-death-spirals), this <b>spills</b> the per-asset record to
 * an {@link LsmSortedStore} during the fold: writes are buffered into a bounded memtable and
 * flushed sequentially to bloom-filtered runs on the big disk, so the fold stays CPU-bound with a
 * flat heap.
 *
 * <p><b>Latest-mint-wins.</b> The store keeps only the fields the export's {@link
 * com.zw3rk.bean.index.cnt.TokenMetadataResolver} actually reads (name / image / mediaType /
 * description, plus the resolved {@code ticker} / {@code decimals} / {@code url} property values
 * and whether the property map was non-empty), tagged with a monotonic fold <em>sequence</em> and
 * the mint provenance (slot / block / txId). Because a later mint gets a higher sequence, a {@link
 * MergePolicy.Accumulate} "max-by-sequence" op collapses all of a key's partial values - across the
 * memtable and every run, in any merge order (the op is commutative and associative) - to the
 * single latest mint. That reproduces exactly what {@link AssetMetadataProjection}'s in-order
 * overwrites hold, so {@link #cip25Record} returns a byte-identical {@link
 * AssetMetadataProjection.Cip25Record} and the emitted {@code cnt_asset_metadata} rows are
 * unchanged.
 *
 * <p>The per-record value body is delegated to the shared {@link Cip25RecordCodec}, the same codec
 * the maintained RocksDB {@code ASSET_CIP25} column family uses, so the two off-heap CIP-25 stores
 * encode byte-identically and cannot drift. This store prefixes the codec body with its own 8-byte
 * fold {@code sequence} (needed by the "max-by-sequence" merge); the CF omits it (a RocksDB point
 * put is already last-write-wins in fold order).
 *
 * <p>Single-threaded: the fold writes, then {@link #seal} compacts to one run, then the emit reads.
 */
public final class OnDiskCip25Records implements Cip25RecordSource, AutoCloseable {

  // 128 MiB memtable + 10 bloom bits/key mirror the CNT holder spill (CntAssetSnapshotProjection):
  // the memtable is the only heap the spill holds, so this is the fold's CIP-25 memory ceiling.
  private static final long FLUSH_BUDGET_BYTES = 128L << 20;
  private static final int BLOOM_BITS = 10;
  private static final String STORE_NAME = "cntCip25Meta";

  private final LsmSortedStore store;
  private final Path workDir;

  // Monotonic fold-order tag: a later mint gets a higher sequence, so "max-by-sequence" = latest
  // mint. The fold is single-threaded, so a plain counter is a total order over all writes.
  private long seq;

  private OnDiskCip25Records(LsmSortedStore store, Path workDir) {
    this.store = store;
    this.workDir = workDir;
  }

  /**
   * A fresh spill store under {@code workDir}. Any stale directory is cleared first, and {@link
   * #close} removes the whole directory - the spill is transient scratch scoped to one export run.
   */
  public static OnDiskCip25Records create(Path workDir) throws IOException {
    Objects.requireNonNull(workDir, "workDir");
    CntAssetSnapshotProjection.deleteRecursively(workDir);
    LsmSortedStore store =
        LsmSortedStore.create(
            workDir,
            STORE_NAME,
            new MergePolicy.Accumulate(OnDiskCip25Records::maxBySequence),
            FLUSH_BUDGET_BYTES,
            BLOOM_BITS);
    return new OnDiskCip25Records(store, workDir);
  }

  // ================================ ingest ======================================================

  /** Spill one block's positive-mint CIP-25 records, keyed by asset, latest-mint-wins. */
  public void apply(IngestBlock block) {
    AssetMetadataProjection.forEachMintedCip25(
        block, (id, record) -> store.merge(IndexCodecs.assetKey(id), encode(seq++, record)));
  }

  /** Flush + compact the spill to one run for fast point lookups before the emit reads it. */
  public void seal() throws IOException {
    store.compact();
  }

  // ================================ queries =====================================================

  @Override
  public Optional<AssetMetadataProjection.Cip25Record> cip25Record(AssetId id) {
    return store.get(IndexCodecs.assetKey(id)).map(OnDiskCip25Records::decode);
  }

  @Override
  public void close() throws IOException {
    try {
      store.close();
    } finally {
      CntAssetSnapshotProjection.deleteRecursively(workDir);
    }
  }

  // ================================ value codec =================================================
  //
  // Value layout (big-endian): [8] sequence | <Cip25RecordCodec body>. The 8-byte sequence prefix
  // is this store's own (the LsmSortedStore "max-by-sequence" merge needs only those leading
  // bytes);
  // the record body is the SHARED Cip25RecordCodec, so the LSM spill and the RocksDB ASSET_CIP25 CF
  // encode identical record bytes and cannot drift.

  /** The Accumulate op: keep the value with the greater fold sequence (the latest mint). */
  private static byte[] maxBySequence(byte[] a, byte[] b) {
    return Cip25RecordCodec.readLong(a, 0) >= Cip25RecordCodec.readLong(b, 0) ? a : b;
  }

  /** Prepend the 8-byte fold {@code sequence} tag to the shared record body. */
  private static byte[] encode(long sequence, AssetMetadataProjection.Cip25Record record) {
    byte[] body = Cip25RecordCodec.encode(record);
    byte[] out = new byte[8 + body.length];
    for (int b = 0; b < 8; b++) {
      out[b] = (byte) (sequence >>> (8 * (7 - b)));
    }
    System.arraycopy(body, 0, out, 8, body.length);
    return out;
  }

  /** Decode the shared record body, skipping this store's leading 8-byte sequence tag. */
  private static AssetMetadataProjection.Cip25Record decode(byte[] v) {
    return Cip25RecordCodec.decode(v, 8);
  }
}
