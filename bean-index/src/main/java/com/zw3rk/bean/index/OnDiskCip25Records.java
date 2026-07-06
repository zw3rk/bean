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

import com.zw3rk.bean.index.cnt.Cip25Metadata;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.storage.LsmSortedStore;
import com.zw3rk.bean.storage.MergePolicy;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The <b>on-disk, bounded-heap</b> variant of {@link AssetMetadataProjection} for the settled-chain
 * export ({@link CntDexExportMain} {@code --token-metadata}). Where the on-heap projection keeps
 * the whole {@code AssetId → Cip25Record} map resident (fine for the rollback-aware live index,
 * fatal for a from-genesis mainnet fold of ~10M assets whose rich CIP-25 metadata — images, files,
 * attribute maps — pins the heap and GC-death-spirals), this <b>spills</b> the per-asset record to
 * an {@link LsmSortedStore} during the fold: writes are buffered into a bounded memtable and
 * flushed sequentially to bloom-filtered runs on the big disk, so the fold stays CPU-bound with a
 * flat heap.
 *
 * <p><b>Latest-mint-wins.</b> The store keeps only the fields the export's {@link
 * com.zw3rk.bean.index.cnt.TokenMetadataResolver} actually reads (name / image / mediaType /
 * description, plus the resolved {@code ticker} / {@code decimals} / {@code url} property values
 * and whether the property map was non-empty), tagged with a monotonic fold <em>sequence</em> and
 * the mint provenance (slot / block / txId). Because a later mint gets a higher sequence, a {@link
 * MergePolicy.Accumulate} "max-by-sequence" op collapses all of a key's partial values — across the
 * memtable and every run, in any merge order (the op is commutative and associative) — to the
 * single latest mint. That reproduces exactly what {@link AssetMetadataProjection}'s in-order
 * overwrites hold, so {@link #cip25Record} returns a byte-identical {@link
 * AssetMetadataProjection.Cip25Record} and the emitted {@code cnt_asset_metadata} rows are
 * unchanged.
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
   * #close} removes the whole directory — the spill is transient scratch scoped to one export run.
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
  // Value layout (big-endian), designed so max-by-sequence needs only the leading 8 bytes:
  //   [8] sequence | [8] slot | [8] block | [4+n] txId | [1] propertiesNonEmpty
  //   then name, image, mediaType, description, ticker, url as [4+n] length-prefixed UTF-8
  //   (length -1 == null), then decimals as [4+n] length-prefixed two's-complement (-1 == null).
  //
  // Only the fields TokenMetadataResolver reads are stored; decode() reconstructs a Cip25Record
  // whose Cip25Metadata reproduces every read the resolver makes (see reconstructProperties).

  /** The Accumulate op: keep the value with the greater fold sequence (the latest mint). */
  private static byte[] maxBySequence(byte[] a, byte[] b) {
    return readLong(a, 0) >= readLong(b, 0) ? a : b;
  }

  private static byte[] encode(long sequence, AssetMetadataProjection.Cip25Record record) {
    Cip25Metadata md = record.metadata();
    String name = md.name();
    String image = md.image();
    String mediaType = md.mediaType();
    String description = md.description();
    String ticker = asString(md.properties().get("ticker"));
    BigInteger decimals = asBigInteger(md.properties().get("decimals"));
    String url = asString(md.properties().get("url"));
    boolean propertiesNonEmpty = !md.properties().isEmpty();

    byte[] txId = record.txId();
    byte[] nameB = utf8(name);
    byte[] imageB = utf8(image);
    byte[] mediaB = utf8(mediaType);
    byte[] descB = utf8(description);
    byte[] tickerB = utf8(ticker);
    byte[] urlB = utf8(url);
    byte[] decB = decimals == null ? null : decimals.toByteArray();

    int len =
        8 // sequence
            + 8 // slot
            + 8 // block
            + 4
            + txId.length
            + 1 // propertiesNonEmpty
            + lenOf(nameB)
            + lenOf(imageB)
            + lenOf(mediaB)
            + lenOf(descB)
            + lenOf(tickerB)
            + lenOf(urlB)
            + lenOf(decB);

    byte[] out = new byte[len];
    int p = 0;
    p = putLong(out, p, sequence);
    p = putLong(out, p, record.slotNo());
    p = putLong(out, p, record.blockNo());
    p = putBlob(out, p, txId);
    out[p++] = (byte) (propertiesNonEmpty ? 1 : 0);
    p = putNullable(out, p, nameB);
    p = putNullable(out, p, imageB);
    p = putNullable(out, p, mediaB);
    p = putNullable(out, p, descB);
    p = putNullable(out, p, tickerB);
    p = putNullable(out, p, urlB);
    p = putNullable(out, p, decB);
    return out;
  }

  private static AssetMetadataProjection.Cip25Record decode(byte[] v) {
    int[] p = {8}; // skip the leading sequence tag (only needed by the Accumulate op)
    long slot = readLong(v, p[0]);
    p[0] += 8;
    long block = readLong(v, p[0]);
    p[0] += 8;
    byte[] txId = readBlob(v, p);
    boolean propertiesNonEmpty = v[p[0]++] != 0;
    String name = readNullableUtf8(v, p);
    String image = readNullableUtf8(v, p);
    String mediaType = readNullableUtf8(v, p);
    String description = readNullableUtf8(v, p);
    String ticker = readNullableUtf8(v, p);
    String url = readNullableUtf8(v, p);
    byte[] decB = readNullable(v, p);
    BigInteger decimals = decB == null ? null : new BigInteger(decB);

    Map<String, Object> properties =
        reconstructProperties(ticker, decimals, url, propertiesNonEmpty);
    Cip25Metadata metadata = new Cip25Metadata(name, image, mediaType, description, properties);
    return new AssetMetadataProjection.Cip25Record(metadata, slot, block, txId);
  }

  /**
   * A property map that reproduces every read {@link
   * com.zw3rk.bean.index.cnt.TokenMetadataResolver} makes on the original: {@code
   * get("ticker") / get("decimals") / get("url")} return the stored resolved values, and {@code
   * isEmpty()} matches the original. When the original map was non-empty only through keys the
   * resolver never reads (e.g. {@code name} / {@code files} / arbitrary attributes) a single
   * sentinel entry — under a key the resolver never queries — restores the non-emptiness the {@code
   * properties_sources} provenance depends on, without altering any read value.
   */
  private static Map<String, Object> reconstructProperties(
      String ticker, BigInteger decimals, String url, boolean propertiesNonEmpty) {
    Map<String, Object> properties = new LinkedHashMap<>();
    if (ticker != null) {
      properties.put("ticker", ticker);
    }
    if (decimals != null) {
      properties.put("decimals", decimals);
    }
    if (url != null) {
      properties.put("url", url);
    }
    if (propertiesNonEmpty && properties.isEmpty()) {
      properties.put(NONEMPTY_SENTINEL_KEY, Boolean.TRUE);
    }
    return properties;
  }

  // A key no CIP-25 property carries and the resolver never reads; only pins isEmpty()==false.
  private static final String NONEMPTY_SENTINEL_KEY = " cip25.properties.nonempty";

  // ------------------------------------------------------------------ small codec helpers

  private static String asString(Object o) {
    return o instanceof String s ? s : null;
  }

  private static BigInteger asBigInteger(Object o) {
    return o instanceof BigInteger b ? b : null;
  }

  private static byte[] utf8(String s) {
    return s == null ? null : s.getBytes(StandardCharsets.UTF_8);
  }

  private static int lenOf(byte[] blob) {
    return 4 + (blob == null ? 0 : blob.length);
  }

  private static int putLong(byte[] out, int p, long value) {
    for (int b = 0; b < 8; b++) {
      out[p + b] = (byte) (value >>> (8 * (7 - b)));
    }
    return p + 8;
  }

  private static int putBlob(byte[] out, int p, byte[] blob) {
    p = putInt(out, p, blob.length);
    System.arraycopy(blob, 0, out, p, blob.length);
    return p + blob.length;
  }

  private static int putNullable(byte[] out, int p, byte[] blob) {
    if (blob == null) {
      return putInt(out, p, -1);
    }
    return putBlob(out, p, blob);
  }

  private static int putInt(byte[] out, int p, int value) {
    out[p] = (byte) (value >>> 24);
    out[p + 1] = (byte) (value >>> 16);
    out[p + 2] = (byte) (value >>> 8);
    out[p + 3] = (byte) value;
    return p + 4;
  }

  private static long readLong(byte[] v, int p) {
    long r = 0;
    for (int b = 0; b < 8; b++) {
      r = (r << 8) | (v[p + b] & 0xffL);
    }
    return r;
  }

  private static int readInt(byte[] v, int p) {
    return ((v[p] & 0xff) << 24)
        | ((v[p + 1] & 0xff) << 16)
        | ((v[p + 2] & 0xff) << 8)
        | (v[p + 3] & 0xff);
  }

  private static byte[] readBlob(byte[] v, int[] p) {
    int len = readInt(v, p[0]);
    p[0] += 4;
    byte[] out = new byte[len];
    System.arraycopy(v, p[0], out, 0, len);
    p[0] += len;
    return out;
  }

  private static byte[] readNullable(byte[] v, int[] p) {
    int len = readInt(v, p[0]);
    p[0] += 4;
    if (len < 0) {
      return null;
    }
    byte[] out = new byte[len];
    System.arraycopy(v, p[0], out, 0, len);
    p[0] += len;
    return out;
  }

  private static String readNullableUtf8(byte[] v, int[] p) {
    byte[] blob = readNullable(v, p);
    return blob == null ? null : new String(blob, StandardCharsets.UTF_8);
  }
}
