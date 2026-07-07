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

import static com.zw3rk.bean.index.IndexCodecs.OUTPUT_REF_KEY_BYTES;
import static com.zw3rk.bean.index.IndexCodecs.assetIdFromKey;
import static com.zw3rk.bean.index.IndexCodecs.assetKey;
import static com.zw3rk.bean.index.IndexCodecs.credKey;
import static com.zw3rk.bean.index.IndexCodecs.decodeMetadata;
import static com.zw3rk.bean.index.IndexCodecs.readLong;
import static com.zw3rk.bean.index.IndexCodecs.refFromKey;
import static com.zw3rk.bean.index.IndexCodecs.refKey;
import static com.zw3rk.bean.index.IndexCodecs.slotKey;

import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.index.RocksDbIndex.Cf;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.Consumer;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.Slice;

/**
 * A read-only {@link QueryIndex} view over a {@link RocksDbIndex}-written store, opened in RocksDB
 * <em>secondary</em>, <em>read-only</em>, or <em>checkpoint</em> mode so the offline analytics
 * export can read the live serving node's store <em>without</em> contending for its exclusive
 * single-writer lock (ADR-0037, ADR-0039).
 *
 * <ul>
 *   <li><b>SECONDARY</b> ({@link RocksDB#openAsSecondary}) — a read follower that tails a live
 *       primary. It contends for no lock, adds near-zero disk (shares the primary's SSTs; writes
 *       only a small info-log dir), and refreshes on demand via {@link #catchUp()} ({@code
 *       tryCatchUpWithPrimary}). Freshness is <b>flush-bounded</b>: it sees the primary's data only
 *       up to the last flushed WAL/manifest. Correct for a settled export (tip well behind the live
 *       window), but never assume it is tip-current.
 *   <li><b>READ_ONLY</b> ({@link RocksDB#openReadOnly}) — a one-shot static snapshot at open.
 *       Simpler, but carries a compaction-file-deletion race under an active primary; {@link
 *       #catchUp()} is a no-op (reopen to refresh).
 *   <li><b>CHECKPOINT</b> ({@link RocksDB#openReadOnly} of an independent {@link
 *       org.rocksdb.Checkpoint} dir) — a frozen, tip-aligned snapshot the node created on its live
 *       primary via {@link RocksDbIndex#checkpoint(Path)}. No live primary, no compaction race, no
 *       lock: the exact-diff source for the tip-aligned RocksDB-vs-LSM comparison (ADR-0039 §5.2).
 * </ul>
 *
 * <p>This is <b>not</b> a {@link RocksDbIndex}: that constructor rebuilds projections and assumes a
 * writable primary. This view only reads column families directly, mirroring {@code RocksDbIndex}'s
 * query bodies and reusing the identical codecs ({@link IndexCodecs} / {@link MatchCodec}), so it
 * drops into the existing {@code DexCntEnricher} / CNT emit path as a {@link QueryIndex}. The CNT
 * emit reads the maintained {@code ASSET_HOLDER_COUNT} / {@code ASSET_SUPPLY} / {@code
 * ASSET_FIRST_MINT} projections directly ({@link #assetHolderCount} / {@link
 * #forEachPositiveAsset}) — never the {@code matchesByAsset} rescan the sort-merge fallback avoids.
 */
final class RocksDbReadView implements QueryIndex, Cip25RecordSource, AutoCloseable {

  /** Coexistence read-mode. */
  enum Mode {
    SECONDARY,
    READ_ONLY,
    /**
     * A frozen {@link org.rocksdb.Checkpoint} directory opened read-only (ADR-0039 §5.2). It is
     * functionally a {@link #READ_ONLY} open of an <em>independent</em>, complete snapshot dir (its
     * own MANIFEST + SSTs, no live primary), so it carries no compaction-file-deletion race and
     * {@link #catchUp()} is a no-op — the tip is frozen by construction. This is the exact-diff
     * path: the node freezes the store at the LSM's build tip via {@link
     * RocksDbIndex#checkpoint(java.nio.file.Path)}, and the export opens the checkpoint here with
     * no writer-lock conflict, so a full-export diff against the LSM at the same tip is byte-exact.
     */
    CHECKPOINT
  }

  // Meta keys + projection markers — replicated from RocksDbIndex (they are stable UTF-8 keys).
  // Drift
  // is caught loudly by RocksDbReadViewTest (a store freshly written by RocksDbIndex must open, be
  // schema-valid, and report the holder projection ready).
  private static final byte[] META_SCHEMA = utf8("schema");
  private static final byte[] META_BACKEND = utf8("backend");
  private static final byte[] META_TIP = utf8("tip");
  private static final byte[] META_MATCH_COUNT = utf8("matchCount");
  private static final byte[] META_HOLDER_PROJECTION_VERSION = utf8("holderProjectionVersion");
  private static final byte[] META_HOLDER_PROJECTION_STATE = utf8("holderProjectionState");
  private static final byte[] META_CIP25_PROJECTION_VERSION = utf8("cip25ProjectionVersion");
  private static final byte[] META_CIP25_PROJECTION_STATE = utf8("cip25ProjectionState");
  private static final byte[] BACKEND_NAME = utf8("rocksdb");
  private static final byte[] PROJECTION_CURRENT = utf8("current");
  private static final int HOLDER_PROJECTION_VERSION = 2;
  private static final int CIP25_PROJECTION_VERSION = 1;

  private static final Comparator<Match> MATCH_ORDER =
      Comparator.comparing(Match::createdAt).thenComparing(Match::ref);

  private final Mode mode;
  private final Path secondaryDir;
  private final boolean secondaryDirIsTemp;
  private final RocksDbSchema.ReadOpenOptions options;
  private final List<ColumnFamilyHandle> handles;
  private final Map<Cf, ColumnFamilyHandle> cf = new EnumMap<>(Cf.class);
  private final RocksDB db;
  private volatile IndexPoint tip;
  private volatile long matchCount;
  private volatile boolean holderProjectionReady;
  private volatile boolean cip25ProjectionReady;
  private volatile boolean closed;

  /**
   * Open a secondary read view following the writer's {@code primaryDir}. {@code secondaryDir}
   * holds only the secondary's small info-log; it is created if missing. A {@code null} {@code
   * secondaryDir} allocates (and, on {@link #close()}, removes) a temp dir.
   */
  static RocksDbReadView openSecondary(Path primaryDir, Path secondaryDir) throws IOException {
    Path scratch = secondaryDir;
    boolean temp = false;
    if (scratch == null) {
      scratch = Files.createTempDirectory("bean-rocksdb-secondary");
      temp = true;
    } else {
      Files.createDirectories(scratch);
    }
    return new RocksDbReadView(Mode.SECONDARY, primaryDir, scratch, temp);
  }

  /** Open a one-shot read-only snapshot of the writer's {@code primaryDir}. */
  static RocksDbReadView openReadOnly(Path primaryDir) throws IOException {
    return new RocksDbReadView(Mode.READ_ONLY, primaryDir, null, false);
  }

  /**
   * Open a frozen {@link org.rocksdb.Checkpoint} snapshot dir read-only (ADR-0039 §5.2). The {@code
   * checkpointDir} is an independent, complete store created by {@link
   * RocksDbIndex#checkpoint(Path)} on the live primary; opening it here needs no writer lock and
   * sees a tip frozen at checkpoint time.
   */
  static RocksDbReadView openCheckpoint(Path checkpointDir) throws IOException {
    return new RocksDbReadView(Mode.CHECKPOINT, checkpointDir, null, false);
  }

  private RocksDbReadView(Mode mode, Path primaryDir, Path secondaryDir, boolean secondaryDirIsTemp)
      throws IOException {
    this.mode = Objects.requireNonNull(mode, "mode");
    Objects.requireNonNull(primaryDir, "primaryDir");
    this.secondaryDir = secondaryDir;
    this.secondaryDirIsTemp = secondaryDirIsTemp;
    this.options = RocksDbSchema.openReadOptions(RocksDbSchema.configuredReadBlockCacheBytes());
    this.handles = new ArrayList<>(Cf.values().length + 1);
    RocksDB opened = null;
    try {
      opened =
          switch (mode) {
            case SECONDARY ->
                RocksDB.openAsSecondary(
                    options.dbOptions(),
                    primaryDir.toString(),
                    secondaryDir.toString(),
                    options.descriptors(),
                    handles);
            case READ_ONLY, CHECKPOINT ->
                RocksDB.openReadOnly(
                    options.dbOptions(), primaryDir.toString(), options.descriptors(), handles);
          };
      this.db = opened;
      // handles[0] is DEFAULT; the rest align with Cf.values() in declaration order.
      for (int i = 0; i < Cf.values().length; i++) {
        cf.put(Cf.values()[i], handles.get(i + 1));
      }
      validateSchema(primaryDir);
      refreshState();
    } catch (RocksDBException e) {
      cleanupOnOpenFailure(opened);
      throw new IOException("failed to open RocksDB read view at " + primaryDir, e);
    } catch (RuntimeException e) {
      cleanupOnOpenFailure(opened);
      throw e;
    }
  }

  private void cleanupOnOpenFailure(RocksDB opened) {
    for (ColumnFamilyHandle handle : handles) {
      handle.close();
    }
    if (opened != null) {
      opened.close();
    }
    options.close();
    deleteTempSecondaryDir();
  }

  private void validateSchema(Path primaryDir) throws RocksDBException {
    byte[] schema = get(Cf.META, META_SCHEMA);
    if (schema == null || ByteBuffer.wrap(schema).getInt() != RocksDbSchema.SCHEMA_VERSION) {
      throw new IllegalStateException(
          "RocksDB read view schema mismatch at "
              + primaryDir
              + " (expected "
              + RocksDbSchema.SCHEMA_VERSION
              + ")");
    }
    byte[] backend = get(Cf.META, META_BACKEND);
    if (backend == null || !Arrays.equals(backend, BACKEND_NAME)) {
      throw new IllegalStateException(
          "RocksDB read view backend marker missing/invalid at " + primaryDir);
    }
  }

  /**
   * Refresh the on-demand secondary from the live primary ({@code tryCatchUpWithPrimary} replays
   * the primary's MANIFEST + WAL) and re-read tip / matchCount / projection readiness. No-op in
   * read-only and checkpoint modes (a static/frozen snapshot; reopen to refresh).
   */
  synchronized void catchUp() {
    ensureOpen();
    if (mode == Mode.SECONDARY) {
      try {
        db.tryCatchUpWithPrimary();
      } catch (RocksDBException e) {
        throw new IllegalStateException("failed to catch RocksDB secondary up with primary", e);
      }
    }
    try {
      refreshState();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to refresh RocksDB read view state", e);
    }
  }

  private void refreshState() throws RocksDBException {
    this.tip = decodeNullablePoint(get(Cf.META, META_TIP));
    byte[] mc = get(Cf.META, META_MATCH_COUNT);
    this.matchCount = mc == null ? 0L : ByteBuffer.wrap(mc).getLong();
    this.holderProjectionReady = readHolderProjectionReady();
    this.cip25ProjectionReady = readCip25ProjectionReady();
  }

  private boolean readHolderProjectionReady() throws RocksDBException {
    byte[] version = get(Cf.META, META_HOLDER_PROJECTION_VERSION);
    if (version == null || ByteBuffer.wrap(version).getInt() != HOLDER_PROJECTION_VERSION) {
      return false;
    }
    byte[] state = get(Cf.META, META_HOLDER_PROJECTION_STATE);
    return state != null && Arrays.equals(state, PROJECTION_CURRENT);
  }

  private boolean readCip25ProjectionReady() throws RocksDBException {
    byte[] version = get(Cf.META, META_CIP25_PROJECTION_VERSION);
    if (version == null || ByteBuffer.wrap(version).getInt() != CIP25_PROJECTION_VERSION) {
      return false;
    }
    byte[] state = get(Cf.META, META_CIP25_PROJECTION_STATE);
    return state != null && Arrays.equals(state, PROJECTION_CURRENT);
  }

  /**
   * {@code true} iff the maintained {@code ASSET_HOLDER_COUNT} projection is current — i.e. the
   * store was built through {@code finishSettledBackfill} / live {@code apply}. When {@code false}
   * the CNT emit must fall back to the LSM sort-merge (a store built without the projection would
   * report 0 holders).
   */
  synchronized boolean holderProjectionReady() {
    return holderProjectionReady;
  }

  /**
   * {@code true} iff the maintained {@code ASSET_CIP25} projection is current - i.e. the store was
   * built with CIP-25 capture on the ingest path (a from-genesis {@code applySettled} fold or live
   * {@code apply}, or a {@code Cip25BackfillMain} run). When {@code true} the CNT+metadata export
   * reads CIP-25 straight from the CF and opens no ImmutableDB (fold-free, #96); when {@code false}
   * it must fall back to folding the ImmutableDB ({@code --immutabledb}) or fail fast.
   */
  synchronized boolean cip25ProjectionReady() {
    return cip25ProjectionReady;
  }

  Mode mode() {
    return mode;
  }

  // ------------------------------------------------------------------- QueryIndex read surface

  @Override
  public synchronized Optional<IndexPoint> tip() {
    return Optional.ofNullable(tip);
  }

  @Override
  public synchronized int matchCount() {
    return Math.toIntExact(matchCount);
  }

  @Override
  public synchronized Optional<Match> getMatch(OutputRef ref) {
    byte[] rk = refKey(ref);
    try {
      byte[] create = get(Cf.MATCHES, rk);
      return create == null ? Optional.empty() : Optional.of(decodeMatch(rk, create));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB match", e);
    }
  }

  private Match decodeMatch(byte[] rk, byte[] create) throws RocksDBException {
    Match match = MatchCodec.decode(create);
    byte[] spend = get(Cf.SPENT_AT, rk);
    return spend == null ? match : match.withSpend(MatchCodec.decodeSpend(spend));
  }

  @Override
  public synchronized List<Match> matchesByAddress(byte[] address) {
    return resolve(scanCompositeRefs(Cf.BY_ADDRESS, variablePrefix(address)));
  }

  @Override
  public synchronized List<Match> matchesByPaymentCredential(Credential cred) {
    return resolve(scanCompositeRefs(Cf.BY_PAYMENT_CRED, variablePrefix(credKey(cred))));
  }

  @Override
  public synchronized List<Match> matchesByStakeCredential(Credential cred) {
    return resolve(scanCompositeRefs(Cf.BY_STAKE_CRED, variablePrefix(credKey(cred))));
  }

  @Override
  public synchronized List<Match> matchesByAsset(AssetId asset) {
    return resolve(scanCompositeRefs(Cf.BY_ASSET, variablePrefix(assetKey(asset))));
  }

  @Override
  public synchronized List<Match> matchesByPolicy(byte[] policyId) {
    return resolve(scanCompositeRefs(Cf.BY_POLICY, policyId));
  }

  @Override
  public synchronized List<Match> createdBy(byte[] txId) {
    return resolve(scanCompositeRefs(Cf.BY_CREATING_TX, txId));
  }

  @Override
  public synchronized List<Match> spentBy(byte[] txId) {
    return resolve(scanCompositeRefs(Cf.BY_SPENDING_TX, txId));
  }

  @Override
  public synchronized Optional<byte[]> datum(byte[] hash) {
    try {
      return Optional.ofNullable(get(Cf.DATUM_BY_HASH, hash));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB datum", e);
    }
  }

  @Override
  public synchronized Optional<ScriptEntry> script(byte[] hash) {
    try {
      byte[] bytes = get(Cf.SCRIPT_BY_HASH, hash);
      return bytes == null ? Optional.empty() : Optional.of(IndexCodecs.decodeScript(bytes));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB script", e);
    }
  }

  @Override
  public synchronized List<MetadataEntry> metadata(long slot) {
    List<MetadataEntry> out = new ArrayList<>();
    for (byte[] value : scanValues(Cf.METADATA_BY_SLOT, slotKey(slot))) {
      out.add(decodeMetadata(value));
    }
    return out;
  }

  @Override
  public synchronized void forEachMetadata(java.util.function.Consumer<MetadataEntry> consumer) {
    for (byte[] value : scanValues(Cf.METADATA_BY_SLOT, null)) {
      consumer.accept(decodeMetadata(value));
    }
  }

  @Override
  public synchronized Optional<TxRecord> tx(byte[] txId) {
    try {
      byte[] bytes = get(Cf.TX_BY_ID, txId);
      return bytes == null ? Optional.empty() : Optional.of(IndexCodecs.decodeTxRecord(bytes));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB transaction record", e);
    }
  }

  @Override
  public synchronized BigInteger assetSupply(AssetId asset) {
    try {
      byte[] bytes = get(Cf.ASSET_SUPPLY, assetKey(asset));
      return bytes == null ? BigInteger.ZERO : new BigInteger(bytes);
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB asset supply", e);
    }
  }

  /**
   * The asset's latest positive-mint CIP-25 record - one {@code ASSET_CIP25} point get decoded via
   * the shared {@link Cip25RecordCodec} (mirror of {@link #assetSupply}). This makes the read view
   * a {@link Cip25RecordSource}, so the CNT metadata emit ({@code
   * CntAssetMetadataSnapshotProjection.emitFromQueryIndex}) resolves CIP-25 straight from the CF -
   * byte-identically to the {@link OnDiskCip25Records} fold oracle (same codec, same extractor).
   */
  @Override
  public synchronized Optional<AssetMetadataProjection.Cip25Record> cip25Record(AssetId asset) {
    try {
      byte[] bytes = get(Cf.ASSET_CIP25, assetKey(asset));
      return bytes == null ? Optional.empty() : Optional.of(Cip25RecordCodec.decode(bytes));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB CIP-25 record", e);
    }
  }

  @Override
  public synchronized OptionalLong assetFirstMintSlot(AssetId asset) {
    try {
      byte[] bytes = get(Cf.ASSET_FIRST_MINT, assetKey(asset));
      return bytes == null ? OptionalLong.empty() : OptionalLong.of(readLong(bytes, 0));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB first mint", e);
    }
  }

  @Override
  public synchronized List<AssetId> mintedAssets() {
    List<AssetId> out = new ArrayList<>();
    try (ReadOptions readOptions = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(Cf.ASSET_SUPPLY), readOptions)) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        out.add(assetIdFromKey(it.key()));
      }
      it.status();
      return out;
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB minted assets", e);
    }
  }

  @Override
  public synchronized List<Match> allMatches() {
    List<Match> out = new ArrayList<>();
    try (ReadOptions readOptions = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(Cf.MATCHES), readOptions)) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        out.add(decodeMatch(it.key(), it.value()));
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to scan RocksDB matches", e);
    }
    out.sort(MATCH_ORDER);
    return out;
  }

  // ---------------------------------------------------------- projection reads (the fast path)

  /**
   * The precomputed distinct-holder tally for {@code asset} — a single {@code ASSET_HOLDER_COUNT}
   * point get, the projection {@link RocksDbIndex#apply} maintains and {@code
   * finishSettledBackfill} rebuilds. The CNT emit reads this instead of re-deriving holders through
   * {@code matchesByAsset} (ADR-0039 decision point 5).
   */
  synchronized long assetHolderCount(AssetId asset) {
    try {
      byte[] bytes = get(Cf.ASSET_HOLDER_COUNT, assetKey(asset));
      return bytes == null ? 0L : readLong(bytes, 0);
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB holder count", e);
    }
  }

  /** One positive-supply asset with its precomputed supply, holder count, and first-mint slot. */
  @FunctionalInterface
  interface PositiveAssetVisitor {
    void visit(AssetId asset, BigInteger supply, long holderCount, OptionalLong firstMintSlot);
  }

  /**
   * Co-scan {@code ASSET_SUPPLY} (keeping {@code signum > 0}) joined with {@code ASSET_FIRST_MINT}
   * + {@code ASSET_HOLDER_COUNT}, batching the two scalar joins through {@code multiGetAsList}.
   * This is the CNT emit's whole read path: three small projection CFs, sequential over supply,
   * never the 46 GB {@code matches}/{@code byAsset} data and never a sort-merge. Requires the
   * holder projection to be current ({@link #holderProjectionReady()}).
   */
  synchronized void forEachPositiveAsset(PositiveAssetVisitor visitor) {
    Objects.requireNonNull(visitor, "visitor");
    ensureOpen();
    if (!holderProjectionReady) {
      throw new IllegalStateException(
          "RocksDB holder projection is not current; the CNT emit needs a store built through"
              + " finishSettledBackfill (use the --off-heap-index LSM fallback)");
    }
    int batchSize = 4096;
    List<AssetId> assets = new ArrayList<>(batchSize);
    List<BigInteger> supplies = new ArrayList<>(batchSize);
    List<byte[]> keys = new ArrayList<>(batchSize);
    try (ReadOptions readOptions = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(Cf.ASSET_SUPPLY), readOptions)) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        BigInteger supply = new BigInteger(it.value());
        if (supply.signum() <= 0) {
          continue;
        }
        assets.add(assetIdFromKey(it.key()));
        supplies.add(supply);
        keys.add(it.key().clone());
        if (assets.size() >= batchSize) {
          flushPositiveAssetBatch(assets, supplies, keys, visitor);
        }
      }
      it.status();
      flushPositiveAssetBatch(assets, supplies, keys, visitor);
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to co-scan RocksDB asset projections", e);
    }
  }

  private void flushPositiveAssetBatch(
      List<AssetId> assets,
      List<BigInteger> supplies,
      List<byte[]> keys,
      PositiveAssetVisitor visitor)
      throws RocksDBException {
    if (assets.isEmpty()) {
      return;
    }
    List<byte[]> firstMints = multiGet(Cf.ASSET_FIRST_MINT, keys);
    List<byte[]> holderCounts = multiGet(Cf.ASSET_HOLDER_COUNT, keys);
    for (int i = 0; i < assets.size(); i++) {
      byte[] fm = firstMints.get(i);
      OptionalLong firstMint = fm == null ? OptionalLong.empty() : OptionalLong.of(readLong(fm, 0));
      byte[] hc = holderCounts.get(i);
      long holders = hc == null ? 0L : readLong(hc, 0);
      visitor.visit(assets.get(i), supplies.get(i), holders, firstMint);
    }
    assets.clear();
    supplies.clear();
    keys.clear();
  }

  /**
   * Batched point get over one column family via {@code multiGetAsList} — one JNI batch with
   * internal locality sorting, strictly better than N {@code db.get} calls. The returned list is
   * positionally aligned with {@code keys} ({@code null} where a key is absent).
   */
  synchronized List<byte[]> multiGet(Cf c, List<byte[]> keys) {
    ensureOpen();
    if (keys.isEmpty()) {
      return List.of();
    }
    ColumnFamilyHandle h = handle(c);
    List<ColumnFamilyHandle> cfs = new ArrayList<>(keys.size());
    for (int i = 0; i < keys.size(); i++) {
      cfs.add(h);
    }
    try {
      return db.multiGetAsList(cfs, keys);
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed RocksDB multiGet on " + c, e);
    }
  }

  // ------------------------------------------------- streaming candidate scans (fast-backfill)

  /**
   * Stream every match holding an asset under {@code policyId} — a {@code BY_POLICY} prefix scan
   * joined to {@code MATCHES ⋈ SPENT_AT} — in ascending {@code refKey} order, without materializing
   * the whole {@link #matchesByPolicy} list on heap. This is the RocksDB equivalent of {@link
   * OffHeapIndex#forEachMatchByAssetPrefix} used by the SundaeSwap V3 fast backfill: it narrows the
   * candidate stream to one policy (the pool-NFT policy) instead of replaying every settled block,
   * and it is byte-identical to the LSM path because the {@code BY_POLICY} CF is naturally deduped
   * per {@code (policy, ref)} and ordered by {@code refKey} — exactly the sorted, spend-joined set
   * {@code forEachMatchByAssetPrefix} yields over the same chain. (For SundaeSwap the pool policy
   * mints only pool NFTs, so the by-policy candidate set coincides with the by-pool-NFT-prefix set;
   * any non-pool-NFT under the policy is dropped downstream by {@code poolIdOf}, so the emitted
   * rows are identical regardless.)
   */
  synchronized void forEachMatchByPolicy(byte[] policyId, Consumer<Match> consumer) {
    ensureOpen();
    Objects.requireNonNull(policyId, "policyId");
    Objects.requireNonNull(consumer, "consumer");
    SortedSet<byte[]> refKeys = new TreeSet<>(Arrays::compareUnsigned);
    collectCompositeRefKeys(Cf.BY_POLICY, policyId, refKeys);
    emitMatchesByRefKeys(refKeys, consumer);
  }

  /**
   * Stream the matches for {@code refs} as fully-formed {@link Match}es ({@code MATCHES ⋈
   * SPENT_AT}), in ascending {@code refKey} order — the RocksDB equivalent of {@link
   * OffHeapIndex#forEachMatchByRefs}. Absent refs are skipped. Ascending-refKey iteration keeps the
   * emitted order byte-identical to the LSM sort-merge over the same ref set.
   */
  synchronized void forEachMatchByRefs(Set<OutputRef> refs, Consumer<Match> consumer) {
    ensureOpen();
    Objects.requireNonNull(refs, "refs");
    Objects.requireNonNull(consumer, "consumer");
    if (refs.isEmpty()) {
      return;
    }
    SortedSet<byte[]> refKeys = new TreeSet<>(Arrays::compareUnsigned);
    for (OutputRef ref : refs) {
      refKeys.add(refKey(ref));
    }
    emitMatchesByRefKeys(refKeys, consumer);
  }

  /**
   * Collect the trailing {@code refKey}s of a composite secondary-index CF whose keys start with
   * {@code prefix} (e.g. {@code BY_POLICY = policyId ‖ refKey}) into {@code out}, deduped + sorted
   * by the caller's {@link SortedSet}. Bounded by an iterate-upper-bound prefix slice, so it never
   * scans past the prefix range.
   */
  private void collectCompositeRefKeys(Cf c, byte[] prefix, SortedSet<byte[]> out) {
    Slice upper = prefixUpperBoundSlice(prefix);
    try (ReadOptions readOptions = new ReadOptions().setFillCache(false);
        RocksIterator it = seekIterator(c, prefix, upper, readOptions)) {
      for (it.seek(prefix); it.isValid() && startsWith(it.key(), prefix); it.next()) {
        byte[] key = it.key();
        out.add(Arrays.copyOfRange(key, key.length - OUTPUT_REF_KEY_BYTES, key.length));
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to scan RocksDB secondary index " + c, e);
    } finally {
      if (upper != null) {
        upper.close();
      }
    }
  }

  /**
   * Emit the {@link Match} for each {@code refKey} (skipping absent ones), joining {@code SPENT_AT}
   * via {@link #decodeMatch}. Visited in the {@link SortedSet}'s ascending-refKey order, mirroring
   * {@link OffHeapIndex}'s {@code forEachMatchBySortedRefKeys}.
   */
  private void emitMatchesByRefKeys(SortedSet<byte[]> refKeys, Consumer<Match> consumer) {
    for (byte[] rk : refKeys) {
      try {
        byte[] create = get(Cf.MATCHES, rk);
        if (create != null) {
          consumer.accept(decodeMatch(rk, create));
        }
      } catch (RocksDBException e) {
        throw new IllegalStateException("failed to stream RocksDB match", e);
      }
    }
  }

  // ------------------------------------------------------------------------------- internals

  private List<Match> resolve(List<OutputRef> refs) {
    if (refs.isEmpty()) {
      return List.of();
    }
    List<Match> out = new ArrayList<>(refs.size());
    for (OutputRef ref : refs) {
      getMatch(ref).ifPresent(out::add);
    }
    out.sort(MATCH_ORDER);
    return out;
  }

  private List<OutputRef> scanCompositeRefs(Cf c, byte[] prefix) {
    List<OutputRef> refs = new ArrayList<>();
    Slice upper = prefixUpperBoundSlice(prefix);
    try (ReadOptions readOptions = new ReadOptions().setFillCache(false);
        RocksIterator it = seekIterator(c, prefix, upper, readOptions)) {
      for (it.seek(prefix); it.isValid() && startsWith(it.key(), prefix); it.next()) {
        byte[] key = it.key();
        refs.add(
            refFromKey(Arrays.copyOfRange(key, key.length - OUTPUT_REF_KEY_BYTES, key.length)));
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to scan RocksDB secondary index " + c, e);
    } finally {
      if (upper != null) {
        upper.close();
      }
    }
    return refs;
  }

  private List<byte[]> scanValues(Cf c, byte[] prefix) {
    List<byte[]> values = new ArrayList<>();
    Slice upper = prefix == null ? null : prefixUpperBoundSlice(prefix);
    try (ReadOptions readOptions = new ReadOptions().setFillCache(false);
        RocksIterator it = seekIterator(c, prefix, upper, readOptions)) {
      if (prefix == null) {
        for (it.seekToFirst(); it.isValid(); it.next()) {
          values.add(it.value());
        }
      } else {
        for (it.seek(prefix); it.isValid() && startsWith(it.key(), prefix); it.next()) {
          values.add(it.value());
        }
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to scan RocksDB column family " + c, e);
    } finally {
      if (upper != null) {
        upper.close();
      }
    }
    return values;
  }

  private RocksIterator seekIterator(Cf c, byte[] prefix, Slice upper, ReadOptions readOptions) {
    if (prefix != null && upper != null) {
      readOptions.setIterateUpperBound(upper);
    }
    return db.newIterator(handle(c), readOptions);
  }

  private byte[] get(Cf c, byte[] key) throws RocksDBException {
    ensureOpen();
    return db.get(handle(c), key);
  }

  private ColumnFamilyHandle handle(Cf c) {
    ensureOpen();
    return cf.get(c);
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("RocksDB read view is closed");
    }
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    for (ColumnFamilyHandle handle : handles) {
      handle.close();
    }
    db.close();
    options.close();
    deleteTempSecondaryDir();
  }

  private void deleteTempSecondaryDir() {
    if (!secondaryDirIsTemp || secondaryDir == null) {
      return;
    }
    try (var paths = Files.walk(secondaryDir)) {
      for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    } catch (IOException ignored) {
      // Best-effort cleanup of a tiny info-log scratch dir; not fatal to the export.
    }
  }

  // ---- byte-layout helpers (mirror RocksDbIndex; the equivalence test pins them) --------------

  private static byte[] variablePrefix(byte[] prefix) {
    return ByteBuffer.allocate(Integer.BYTES + prefix.length)
        .putInt(prefix.length)
        .put(prefix)
        .array();
  }

  private static boolean startsWith(byte[] bytes, byte[] prefix) {
    if (bytes.length < prefix.length) {
      return false;
    }
    for (int i = 0; i < prefix.length; i++) {
      if (bytes[i] != prefix[i]) {
        return false;
      }
    }
    return true;
  }

  private static Slice prefixUpperBoundSlice(byte[] prefix) {
    byte[] upper = prefixUpperBound(prefix);
    return upper == null ? null : new Slice(upper);
  }

  private static byte[] prefixUpperBound(byte[] prefix) {
    if (prefix == null || prefix.length == 0) {
      return null;
    }
    byte[] upper = prefix.clone();
    for (int i = upper.length - 1; i >= 0; i--) {
      int value = upper[i] & 0xff;
      if (value != 0xff) {
        upper[i] = (byte) (value + 1);
        return Arrays.copyOf(upper, i + 1);
      }
    }
    return null;
  }

  private static IndexPoint decodeNullablePoint(byte[] bytes) {
    if (bytes == null || bytes.length == 0 || bytes[0] == 0) {
      return null;
    }
    ByteBuffer buf = ByteBuffer.wrap(bytes);
    buf.get();
    long slot = buf.getLong();
    byte[] hash = new byte[buf.getInt()];
    buf.get(hash);
    return new IndexPoint(slot, hash);
  }

  private static byte[] utf8(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }
}
