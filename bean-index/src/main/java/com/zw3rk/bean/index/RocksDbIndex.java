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
import static com.zw3rk.bean.index.IndexCodecs.decodeAccountUpdate;
import static com.zw3rk.bean.index.IndexCodecs.decodeMetadata;
import static com.zw3rk.bean.index.IndexCodecs.decodeMintEvent;
import static com.zw3rk.bean.index.IndexCodecs.encodeAccountUpdate;
import static com.zw3rk.bean.index.IndexCodecs.encodeMetadata;
import static com.zw3rk.bean.index.IndexCodecs.encodeMintEvent;
import static com.zw3rk.bean.index.IndexCodecs.encodeScript;
import static com.zw3rk.bean.index.IndexCodecs.encodeTxRecord;
import static com.zw3rk.bean.index.IndexCodecs.readLong;
import static com.zw3rk.bean.index.IndexCodecs.refFromKey;
import static com.zw3rk.bean.index.IndexCodecs.refKey;
import static com.zw3rk.bean.index.IndexCodecs.slotKey;

import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.index.QueryIndex.AccountUpdate;
import com.zw3rk.bean.index.QueryIndex.BlockProtoCount;
import com.zw3rk.bean.index.QueryIndex.MintEvent;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.PriorityQueue;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.BloomFilter;
import org.rocksdb.Cache;
import org.rocksdb.Checkpoint;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.FlushOptions;
import org.rocksdb.LRUCache;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksIterator;
import org.rocksdb.Slice;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

/**
 * Persistent RocksDB-backed {@link LiveIndex}. It consumes the same {@link IndexMutation} stream as
 * {@link InMemoryIndex} and {@link OffHeapIndex}; only the storage representation differs.
 */
public final class RocksDbIndex
    implements LiveIndex, SettledBackfillIndex, AssetAnalytics.LeaderboardSource, AutoCloseable {

  // 2: + mintHistory CF (asset_history, WS-3); 3: + accountUpdates CF (account_updates, increment
  // C);
  // 4: + bySlot CF (tx_outs_epoch, increment E); 5: + blockProto CF (epoch_block_protocols,
  // increment D); 6: + assetMetadata CF (ASSET_CIP25, fold-free CNT metadata export, #96)
  public static final int SCHEMA_VERSION = 6;
  public static final long DEFAULT_BLOCK_CACHE_BYTES = 1024L << 20;

  private static final byte[] EMPTY = new byte[0];
  private static final byte[] META_SCHEMA = utf8("schema");
  private static final byte[] META_BACKEND = utf8("backend");
  private static final byte[] META_TIP = utf8("tip");
  private static final byte[] META_MATCH_COUNT = utf8("matchCount");
  private static final byte[] META_HOLDER_PROJECTION_VERSION = utf8("holderProjectionVersion");
  private static final byte[] META_HOLDER_PROJECTION_STATE = utf8("holderProjectionState");
  private static final byte[] META_HOLDER_PROJECTION_TIP = utf8("holderProjectionTip");
  private static final byte[] META_HOLDER_PROJECTION_MATCH_COUNT =
      utf8("holderProjectionMatchCount");
  private static final byte[] META_SUPPLY_PROJECTION_VERSION = utf8("supplyProjectionVersion");
  private static final byte[] META_CIP25_PROJECTION_VERSION = utf8("cip25ProjectionVersion");
  private static final byte[] META_CIP25_PROJECTION_STATE = utf8("cip25ProjectionState");
  private static final byte[] META_MAX_ROLLBACK_DEPTH = utf8("maxRollbackDepth");
  private static final byte[] META_ROLLBACK_ORDER_HEAD = utf8("rollbackOrderHead");
  private static final byte[] META_ROLLBACK_ORDER_NEXT = utf8("rollbackOrderNext");
  private static final byte[] META_ROLLBACK_ORDER_COUNT = utf8("rollbackOrderCount");
  private static final byte[] META_ROLLBACK_ORDER_PREFIX = utf8("rollbackOrder:");
  private static final byte[] BACKEND_NAME = utf8("rocksdb");
  private static final byte[] PROJECTION_CURRENT = utf8("current");
  private static final byte[] PROJECTION_REBUILDING = utf8("rebuilding");
  private static final int BLOOM_BITS_PER_KEY = 10;
  private static final int TABLE_BLOCK_SIZE = 16 << 10;
  private static final int DEFAULT_LEADERBOARD_CACHE_LIMIT = 100;
  private static final int HOLDER_PROJECTION_VERSION = 2;
  private static final int SUPPLY_PROJECTION_VERSION = 1;
  private static final int CIP25_PROJECTION_VERSION = 1;
  private static final int MIGRATION_BATCH_OPS = 10_000;

  // Package-private (not private) so the read-only export view ({@link RocksDbReadView}) and the
  // shared schema helper ({@link RocksDbSchema}) pin to the exact same column-family enum + order
  // as
  // the writer — a secondary/read-only open must pass byte-identical CF descriptors (ADR-0039).
  enum Cf {
    META("meta"),
    MATCHES("matches"),
    SPENT_AT("spentAt"),
    BY_ADDRESS("byAddress"),
    BY_PAYMENT_CRED("byPaymentCred"),
    BY_STAKE_CRED("byStakeCred"),
    BY_ASSET("byAsset"),
    BY_POLICY("byPolicy"),
    BY_CREATING_TX("byCreatingTx"),
    BY_SPENDING_TX("bySpendingTx"),
    TX_BY_ID("txById"),
    DATUM_BY_HASH("datumByHash"),
    SCRIPT_BY_HASH("scriptByHash"),
    METADATA_BY_SLOT("metadataBySlot"),
    ASSET_SUPPLY("assetSupply"),
    ASSET_FIRST_MINT("assetFirstMint"),
    MINT_HISTORY("mintHistory"),
    ACCOUNT_UPDATES("accountUpdates"),
    BY_SLOT("bySlot"),
    BLOCK_PROTO("blockProto"),
    ROLLBACK_JOURNAL("rollbackJournal"),
    ASSET_ADDRESS_QTY("assetAddressQty"),
    ASSET_HOLDER_COUNT("assetHolderCount"),
    // Per-asset latest positive-mint CIP-25 metadata (label 721), keyed by assetKey(asset) and
    // valued by the shared Cip25RecordCodec. Maintained incrementally on apply/applySettled so the
    // CNT+metadata export reads it instead of re-folding the ImmutableDB (#96). Appended LAST so
    // every existing CF keeps its ordinal (the handle<->Cf mapping is by declaration order).
    ASSET_CIP25("assetMetadata");

    private final byte[] name;

    Cf(String name) {
      this.name = utf8(name);
    }

    /** The column-family name bytes. Returns a copy so the shared array is never mutated. */
    byte[] bytes() {
      return name.clone();
    }
  }

  private final Path dir;
  private final int maxRollbackDepth;
  private final Tuning tuning;
  private final DBOptions dbOptions;
  private final ColumnFamilyOptions cfOptions;
  private final Cache blockCache;
  private final BloomFilter bloomFilter;
  private final BlockBasedTableConfig tableConfig;
  private final WriteOptions writeOptions;
  private final List<ColumnFamilyHandle> handles;
  private final Map<Cf, ColumnFamilyHandle> cf = new EnumMap<>(Cf.class);
  private final RocksDB db;
  private IndexPoint tip;
  private long matchCount;
  private long rollbackOrderHead;
  private long rollbackOrderNext;
  private int rollbackOrderCount;
  private volatile LeaderboardCache topSupplyCache;
  private volatile LeaderboardCache newestCache;
  private volatile LeaderboardCache mostHoldersCache;
  // Count of full leaderboard rebuilds (full-CF scans). A useful serving metric, and lets tests
  // assert that irrelevant blocks (Step 2 selective invalidation) do not trigger a rebuild.
  private final java.util.concurrent.atomic.AtomicLong leaderboardRebuilds =
      new java.util.concurrent.atomic.AtomicLong();
  private StartupTimings startupTimings = StartupTimings.empty();
  private volatile boolean closed;

  // Concurrency gate: every public method synchronizes on this monitor so a reader/writer can never
  // free the native column-family handles / DB while another call is in flight (the use-after-close
  // fix; verified by RocksDbIndexTest.publicNativeSurfaceIsMonitorGuarded). The read/write seam of
  // QueryIndex runs its body under that same monitor — serialized, not a shared read lock.
  @Override
  public synchronized <T> T read(java.util.function.Supplier<T> read) {
    return read.get();
  }

  @Override
  public synchronized void write(Runnable mutate) {
    mutate.run();
  }

  public static RocksDbIndex open(Path dir) throws IOException {
    return open(dir, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH);
  }

  public static RocksDbIndex open(Path dir, Tuning tuning) throws IOException {
    return open(dir, InMemoryIndex.DEFAULT_MAX_ROLLBACK_DEPTH, tuning);
  }

  public static RocksDbIndex open(Path dir, int maxRollbackDepth) throws IOException {
    return open(dir, maxRollbackDepth, Tuning.defaults());
  }

  public static RocksDbIndex open(Path dir, int maxRollbackDepth, Tuning tuning)
      throws IOException {
    return new RocksDbIndex(dir, maxRollbackDepth, tuning);
  }

  private RocksDbIndex(Path dir, int maxRollbackDepth, Tuning tuning) throws IOException {
    long constructorStarted = System.nanoTime();
    if (maxRollbackDepth < 1) {
      throw new IllegalArgumentException("maxRollbackDepth must be >= 1");
    }
    this.dir = dir;
    this.maxRollbackDepth = maxRollbackDepth;
    this.tuning = Objects.requireNonNull(tuning, "tuning");
    Files.createDirectories(dir);
    RocksDB.loadLibrary();
    this.blockCache = new LRUCache(tuning.blockCacheBytes());
    this.bloomFilter = new BloomFilter(BLOOM_BITS_PER_KEY, false);
    this.tableConfig =
        new BlockBasedTableConfig()
            .setBlockCache(blockCache)
            .setBlockSize(TABLE_BLOCK_SIZE)
            .setCacheIndexAndFilterBlocks(true)
            .setCacheIndexAndFilterBlocksWithHighPriority(true)
            .setPinTopLevelIndexAndFilter(true)
            .setPartitionFilters(true)
            .setOptimizeFiltersForMemory(true)
            .setWholeKeyFiltering(true)
            .setFilterPolicy(bloomFilter)
            .setFormatVersion(5);
    this.dbOptions =
        new DBOptions()
            .setCreateIfMissing(true)
            .setCreateMissingColumnFamilies(true)
            .setIncreaseParallelism(Math.max(2, Runtime.getRuntime().availableProcessors()))
            .setMaxBackgroundJobs(Math.max(4, Runtime.getRuntime().availableProcessors() / 2))
            .setBytesPerSync(1L << 20)
            .setWalBytesPerSync(1L << 20)
            .setCompactionReadaheadSize(2L << 20);
    this.cfOptions =
        new ColumnFamilyOptions()
            .setTableFormatConfig(tableConfig)
            .setOptimizeFiltersForHits(true)
            .setLevelCompactionDynamicLevelBytes(true)
            .setWriteBufferSize(128L << 20)
            .setMaxWriteBufferNumber(4);
    this.writeOptions = new WriteOptions();
    this.handles = new ArrayList<>(Cf.values().length + 1);
    RocksDB opened = null;
    try {
      List<ColumnFamilyDescriptor> descriptors = new ArrayList<>(Cf.values().length + 1);
      descriptors.add(new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, cfOptions));
      for (Cf c : Cf.values()) {
        descriptors.add(new ColumnFamilyDescriptor(c.name, cfOptions));
      }
      long rocksDbOpenStarted = System.nanoTime();
      opened = RocksDB.open(dbOptions, dir.toString(), descriptors, handles);
      long rocksDbOpenNanos = System.nanoTime() - rocksDbOpenStarted;
      this.db = opened;
      for (int i = 0; i < Cf.values().length; i++) {
        cf.put(Cf.values()[i], handles.get(i + 1));
      }
      MetadataTimings timings = initializeMetadata();
      this.startupTimings =
          timings.toStartupTimings(rocksDbOpenNanos, System.nanoTime() - constructorStarted);
    } catch (RocksDBException | IOException e) {
      if (opened != null) {
        opened.close();
      }
      closeOpenHandles();
      closeOptions();
      throw new IOException("failed to open RocksDB index at " + dir, e);
    } catch (RuntimeException e) {
      if (opened != null) {
        opened.close();
      }
      closeOpenHandles();
      closeOptions();
      throw e;
    }
  }

  /** Timings captured while opening an existing or fresh RocksDB index. */
  public record StartupTimings(
      long rocksDbOpenNanos,
      long metadataNanos,
      long rollbackOrderNanos,
      long matchCountNanos,
      long supplyProjectionNanos,
      long holderProjectionNanos,
      long leaderboardWarmNanos,
      long totalOpenNanos,
      boolean supplyProjectionRebuilt,
      boolean holderProjectionRebuilt) {

    private static StartupTimings empty() {
      return new StartupTimings(0, 0, 0, 0, 0, 0, 0, 0, false, false);
    }

    public String format() {
      return String.format(
          Locale.ROOT,
          "rocksdbOpen=%.1fms metadata=%.1fms rollbackOrder=%.1fms matchCount=%.1fms"
              + " supplyProjection=%.1fms(rebuilt=%s) holderProjection=%.1fms(rebuilt=%s)"
              + " leaderboardWarm=%.1fms total=%.1fms",
          millis(rocksDbOpenNanos),
          millis(metadataNanos),
          millis(rollbackOrderNanos),
          millis(matchCountNanos),
          millis(supplyProjectionNanos),
          supplyProjectionRebuilt,
          millis(holderProjectionNanos),
          holderProjectionRebuilt,
          millis(leaderboardWarmNanos),
          millis(totalOpenNanos));
    }
  }

  /** RocksDB read tuning. The default lifts block cache from RocksDB's tiny implicit cache. */
  public record Tuning(long blockCacheBytes) {
    public Tuning {
      if (blockCacheBytes <= 0) {
        throw new IllegalArgumentException("blockCacheBytes must be positive");
      }
    }

    public static Tuning defaults() {
      return new Tuning(configuredBlockCacheBytes());
    }

    public static Tuning blockCacheMb(long megabytes) {
      if (megabytes <= 0) {
        throw new IllegalArgumentException("block cache MB must be positive");
      }
      return new Tuning(megabytes << 20);
    }
  }

  public synchronized StartupTimings startupTimings() {
    return startupTimings;
  }

  private MetadataTimings initializeMetadata() throws RocksDBException, IOException {
    long metadataStarted = System.nanoTime();
    byte[] schema = get(Cf.META, META_SCHEMA);
    if (schema == null) {
      try (WriteBatch batch = new WriteBatch()) {
        batch.put(handle(Cf.META), META_SCHEMA, intBytes(SCHEMA_VERSION));
        batch.put(handle(Cf.META), META_BACKEND, BACKEND_NAME);
        batch.put(handle(Cf.META), META_MATCH_COUNT, longBytes(0L));
        batch.put(
            handle(Cf.META), META_HOLDER_PROJECTION_VERSION, intBytes(HOLDER_PROJECTION_VERSION));
        putHolderProjectionMetadata(batch, null, 0L);
        batch.put(
            handle(Cf.META), META_SUPPLY_PROJECTION_VERSION, intBytes(SUPPLY_PROJECTION_VERSION));
        // A fresh store's ASSET_CIP25 CF is trivially current (empty at tip=null); capture keeps it
        // current on every subsequent apply/applySettled, so no rebuild-on-open (unlike supply/
        // holder, the CF cannot be re-derived from other CFs - MINT_HISTORY holds no aux metadata).
        putCip25ProjectionMetadata(batch);
        batch.put(handle(Cf.META), META_MAX_ROLLBACK_DEPTH, intBytes(maxRollbackDepth));
        putRollbackOrderMetadata(batch, 0L, 0L, 0);
        db.write(writeOptions, batch);
      }
      tip = null;
      matchCount = 0L;
      rollbackOrderHead = 0L;
      rollbackOrderNext = 0L;
      rollbackOrderCount = 0;
      long metadataNanos = System.nanoTime() - metadataStarted;
      long warmStarted = System.nanoTime();
      warmLeaderboardCaches();
      return new MetadataTimings(
          metadataNanos, 0, 0, 0, 0, System.nanoTime() - warmStarted, false, false);
    }
    int version = ByteBuffer.wrap(schema).getInt();
    if (version != SCHEMA_VERSION) {
      throw new IllegalStateException("unsupported RocksDB index schema " + version + " at " + dir);
    }
    byte[] backend = get(Cf.META, META_BACKEND);
    if (backend == null || !java.util.Arrays.equals(backend, BACKEND_NAME)) {
      throw new IllegalStateException(
          "RocksDB index backend marker is missing or invalid at " + dir);
    }
    byte[] configuredDepth = get(Cf.META, META_MAX_ROLLBACK_DEPTH);
    if (configuredDepth != null && ByteBuffer.wrap(configuredDepth).getInt() != maxRollbackDepth) {
      throw new IllegalStateException("RocksDB rollback-depth mismatch at " + dir);
    }
    tip = decodeNullablePoint(get(Cf.META, META_TIP));
    // No rollback-journal-present assertion on the current tip: a settled-backfilled index
    // (applySettled / finishSettledBackfill) intentionally carries a tip with no rollback journal
    // (rollbackOrderCount == 0), and reopening it must succeed as a rollback boundary rather than
    // fail closed (RocksDbIndexTest.settledTipWithoutJournalEntryReopensAsRollbackBoundary).
    long metadataNanos = System.nanoTime() - metadataStarted;
    long rollbackStarted = System.nanoTime();
    initializeRollbackOrderMetadata();
    long rollbackNanos = System.nanoTime() - rollbackStarted;
    long matchCountStarted = System.nanoTime();
    matchCount = initializeMatchCount();
    long matchCountNanos = System.nanoTime() - matchCountStarted;
    long supplyStarted = System.nanoTime();
    boolean supplyRebuilt = initializeSupplyProjection();
    long supplyNanos = System.nanoTime() - supplyStarted;
    long holderStarted = System.nanoTime();
    boolean holderRebuilt = initializeHolderProjection();
    long holderNanos = System.nanoTime() - holderStarted;
    long warmStarted = System.nanoTime();
    warmLeaderboardCaches();
    return new MetadataTimings(
        metadataNanos,
        rollbackNanos,
        matchCountNanos,
        supplyNanos,
        holderNanos,
        System.nanoTime() - warmStarted,
        supplyRebuilt,
        holderRebuilt);
  }

  private long initializeMatchCount() throws RocksDBException {
    byte[] bytes = get(Cf.META, META_MATCH_COUNT);
    if (bytes != null) {
      return decodeMetaLong(bytes, "match count");
    }
    long count = countKeys(Cf.MATCHES);
    try (WriteBatch batch = new WriteBatch()) {
      batch.put(handle(Cf.META), META_MATCH_COUNT, longBytes(count));
      db.write(writeOptions, batch);
    }
    return count;
  }

  private boolean initializeHolderProjection() throws RocksDBException {
    byte[] projection = get(Cf.META, META_HOLDER_PROJECTION_VERSION);
    if (isHolderProjectionCurrent(projection)) {
      return false;
    }
    markHolderProjectionRebuilding();
    rebuildHolderProjection();
    try (WriteBatch batch = new WriteBatch()) {
      putHolderProjectionMetadata(batch, tip, matchCount);
      db.write(writeOptions, batch);
    }
    return true;
  }

  private boolean isHolderProjectionCurrent(byte[] projection) throws RocksDBException {
    if (projection == null || ByteBuffer.wrap(projection).getInt() != HOLDER_PROJECTION_VERSION) {
      return false;
    }
    byte[] state = get(Cf.META, META_HOLDER_PROJECTION_STATE);
    if (state == null || !Arrays.equals(state, PROJECTION_CURRENT)) {
      return false;
    }
    byte[] projectionTip = get(Cf.META, META_HOLDER_PROJECTION_TIP);
    if (!Arrays.equals(projectionTip, encodeNullablePoint(tip))) {
      return false;
    }
    byte[] projectionMatchCount = get(Cf.META, META_HOLDER_PROJECTION_MATCH_COUNT);
    return projectionMatchCount != null
        && decodeMetaLong(projectionMatchCount, "holder projection match count") == matchCount;
  }

  private void markHolderProjectionRebuilding() throws RocksDBException {
    try (WriteBatch batch = new WriteBatch()) {
      batch.put(handle(Cf.META), META_HOLDER_PROJECTION_STATE, PROJECTION_REBUILDING);
      db.write(writeOptions, batch);
    }
  }

  private void putHolderProjectionMetadata(WriteBatch batch, IndexPoint projectionTip, long count)
      throws RocksDBException {
    batch.put(handle(Cf.META), META_HOLDER_PROJECTION_VERSION, intBytes(HOLDER_PROJECTION_VERSION));
    batch.put(handle(Cf.META), META_HOLDER_PROJECTION_STATE, PROJECTION_CURRENT);
    batch.put(handle(Cf.META), META_HOLDER_PROJECTION_TIP, encodeNullablePoint(projectionTip));
    batch.put(handle(Cf.META), META_HOLDER_PROJECTION_MATCH_COUNT, longBytes(count));
  }

  /**
   * Stamp the {@code ASSET_CIP25} projection as {@code current}. Unlike the holder/supply markers
   * there is no tip/matchCount interlock: the CF is maintained incrementally on every apply and is
   * never per-block deleted, so "current" simply records that this store was built with CIP-25
   * capture (a store never re-derives it - {@code MINT_HISTORY} holds no aux). The export's {@link
   * RocksDbReadView#cip25ProjectionReady()} gate reads it before choosing the fold-free path.
   */
  private void putCip25ProjectionMetadata(WriteBatch batch) throws RocksDBException {
    batch.put(handle(Cf.META), META_CIP25_PROJECTION_VERSION, intBytes(CIP25_PROJECTION_VERSION));
    batch.put(handle(Cf.META), META_CIP25_PROJECTION_STATE, PROJECTION_CURRENT);
  }

  private void markCip25ProjectionRebuilding() throws RocksDBException {
    try (WriteBatch batch = new WriteBatch()) {
      batch.put(handle(Cf.META), META_CIP25_PROJECTION_STATE, PROJECTION_REBUILDING);
      db.write(writeOptions, batch);
    }
  }

  private boolean initializeSupplyProjection() throws RocksDBException {
    byte[] projection = get(Cf.META, META_SUPPLY_PROJECTION_VERSION);
    boolean needsProjection =
        projection == null || ByteBuffer.wrap(projection).getInt() != SUPPLY_PROJECTION_VERSION;
    if (!needsProjection) {
      return false;
    }
    rebuildSupplyProjection();
    try (WriteBatch batch = new WriteBatch()) {
      batch.put(
          handle(Cf.META), META_SUPPLY_PROJECTION_VERSION, intBytes(SUPPLY_PROJECTION_VERSION));
      db.write(writeOptions, batch);
    }
    return true;
  }

  @Override
  public synchronized void apply(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic apply: block " + block.point() + " is not after tip " + tip);
    }
    try {
      BlockUndo undo = new BlockUndo(tip);
      BlockAssetDeltas deltas = new BlockAssetDeltas();
      RollbackOrderState newOrder;
      long newMatchCount = matchCount;
      try (WriteBatch batch = new WriteBatch()) {
        BatchContext ctx = new BatchContext(batch, undo);
        for (IndexMutation mutation : BlockProjector.project(block)) {
          newMatchCount += applyMutation(ctx, deltas, mutation);
        }
        deltas.flush(ctx);
        captureCip25(ctx, block);
        byte[] journalKey = pointKey(block.point());
        batch.put(handle(Cf.ROLLBACK_JOURNAL), journalKey, encodeUndo(undo));
        batch.put(handle(Cf.META), META_TIP, encodeNullablePoint(block.point()));
        batch.put(handle(Cf.META), META_MATCH_COUNT, longBytes(newMatchCount));
        putHolderProjectionMetadata(batch, block.point(), newMatchCount);
        newOrder = appendRollbackOrder(batch, journalKey);
        db.write(writeOptions, batch);
      }
      tip = block.point();
      matchCount = newMatchCount;
      setRollbackOrder(newOrder);
      // Step 2: invalidate only the leaderboard cache(s) whose source data this block actually
      // changed, instead of all three on every block. Most blocks mint no brand-new asset, so the
      // NEWEST full-CF rescan in particular is skipped, and an ADA-only block rebuilds nothing.
      // Runs
      // under the index write lock (one writer), so the unsynchronized volatile nulls are safe.
      //
      // A holder-count change invalidates ALL THREE caches, not just MOST_HOLDERS: every ranking's
      // RankedToken carries the asset's holderCount (materialized at cache-build time via {@code
      // rankedToken}/{@code assetHolderCount}), so a spend/transfer that moves a holder count
      // without
      // touching supply/first-mint — the common case — would otherwise leave the TOP_SUPPLY/NEWEST
      // rows serving a stale holderCount. (Regression_leaderboard_holdercount_stale_after_spend.)
      if (deltas.supplyChanged()) {
        topSupplyCache = null;
      }
      if (deltas.newFirstMint()) {
        newestCache = null;
      }
      if (deltas.holderCountChanged()) {
        mostHoldersCache = null;
        topSupplyCache = null;
        newestCache = null;
      }
    } catch (RocksDBException | IOException e) {
      throw new IllegalStateException("failed to apply block to RocksDB index", e);
    }
  }

  @Override
  public synchronized void applySettled(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    if (tip != null && block.point().compareTo(tip) <= 0) {
      throw new IllegalArgumentException(
          "non-monotonic settled apply: block " + block.point() + " is not after tip " + tip);
    }
    try {
      long newMatchCount = matchCount;
      try (WriteBatch batch = new WriteBatch()) {
        BatchContext ctx = new BatchContext(batch, null);
        BlockAssetDeltas deltas = new BlockAssetDeltas(false);
        for (IndexMutation mutation : BlockProjector.project(block)) {
          newMatchCount += applyMutation(ctx, deltas, mutation);
        }
        deltas.flush(ctx);
        captureCip25(ctx, block);
        batch.put(handle(Cf.META), META_TIP, encodeNullablePoint(block.point()));
        batch.put(handle(Cf.META), META_MATCH_COUNT, longBytes(newMatchCount));
        batch.delete(handle(Cf.META), META_HOLDER_PROJECTION_VERSION);
        putRollbackOrderMetadata(batch, 0L, 0L, 0);
        db.write(writeOptions, batch);
      }
      tip = block.point();
      matchCount = newMatchCount;
      setRollbackOrder(new RollbackOrderState(0L, 0L, 0));
      invalidateLeaderboardCache();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to apply settled block to RocksDB index", e);
    }
  }

  @Override
  public synchronized void finishSettledBackfill() {
    try {
      initializeHolderProjection();
      // The ASSET_CIP25 CF was populated incrementally by applySettled; (re)stamp it current so a
      // store built from genesis reports cip25ProjectionReady() (idempotent).
      try (WriteBatch batch = new WriteBatch()) {
        putCip25ProjectionMetadata(batch);
        db.write(writeOptions, batch);
      }
      warmLeaderboardCaches();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to finish RocksDB settled backfill", e);
    }
  }

  /**
   * Backfill one settled block's CIP-25 metadata into the {@code ASSET_CIP25} CF <em>only</em> -
   * used by {@link Cip25BackfillMain} to populate the CF for an existing store one-time from the
   * ImmutableDB, without re-running the whole block projection (which would double-count matches).
   * Idempotent: {@code ctx.put} is last-write-wins in fold order and no journal is written. Bracket
   * a run with {@link #markCip25ProjectionRebuilding()} / {@link #markCip25ProjectionCurrent()}.
   */
  public synchronized void backfillCip25(IngestBlock block) {
    Objects.requireNonNull(block, "block");
    try (WriteBatch batch = new WriteBatch()) {
      captureCip25(new BatchContext(batch, null), block);
      db.write(writeOptions, batch);
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to backfill CIP-25 metadata", e);
    }
  }

  /** Mark the {@code ASSET_CIP25} projection {@code rebuilding} (a backfill is in progress). */
  public synchronized void markCip25ProjectionRebuildingPublic() {
    try {
      markCip25ProjectionRebuilding();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to mark CIP-25 projection rebuilding", e);
    }
  }

  /** Mark the {@code ASSET_CIP25} projection {@code current} (a backfill completed). */
  public synchronized void markCip25ProjectionCurrent() {
    try (WriteBatch batch = new WriteBatch()) {
      putCip25ProjectionMetadata(batch);
      db.write(writeOptions, batch);
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to mark CIP-25 projection current", e);
    }
  }

  private int applyMutation(BatchContext ctx, BlockAssetDeltas deltas, IndexMutation mutation)
      throws RocksDBException {
    return switch (mutation) {
      case IndexMutation.PutTx m -> {
        ctx.put(Cf.TX_BY_ID, m.txId(), encodeTxRecord(m.record()));
        yield 0;
      }
      case IndexMutation.PutMetadata m -> {
        ctx.put(Cf.METADATA_BY_SLOT, metadataKey(m.slot(), m.entry()), encodeMetadata(m.entry()));
        yield 0;
      }
      case IndexMutation.PutDatum m -> {
        ctx.putIfAbsent(Cf.DATUM_BY_HASH, m.hash(), m.datum());
        yield 0;
      }
      case IndexMutation.PutScript m -> {
        ctx.putIfAbsent(Cf.SCRIPT_BY_HASH, m.hash(), encodeScript(m.entry()));
        yield 0;
      }
      case IndexMutation.CreateOutput m -> {
        createOutput(ctx, deltas, m.match());
        yield 1;
      }
      case IndexMutation.SpendOutput m -> {
        spendOutput(
            ctx, deltas, m.ref(), m.point(), m.spendingTxId(), m.inputIndex(), m.redeemer());
        yield 0;
      }
      case IndexMutation.ApplyMint m -> {
        applyMint(ctx, deltas, m.asset(), m.quantity(), m.slot(), m.txId());
        yield 0;
      }
      case IndexMutation.PutAccountUpdate m -> {
        ctx.put(
            Cf.ACCOUNT_UPDATES,
            accountUpdateKey(m.stake(), m.slot(), m.txId(), m.type()),
            encodeAccountUpdate(new AccountUpdate(m.type(), m.slot(), m.txId(), m.target())));
        yield 0;
      }
      case IndexMutation.PutBlockProtocol m -> {
        ctx.put(Cf.BLOCK_PROTO, slotKey(m.slot()), IndexCodecs.protoValue(m.major(), m.minor()));
        yield 0;
      }
    };
  }

  private void createOutput(BatchContext ctx, BlockAssetDeltas deltas, Match match)
      throws RocksDBException {
    OutputRef ref = match.ref();
    byte[] rk = refKey(ref);
    ctx.putAssumingAbsent(Cf.MATCHES, rk, MatchCodec.encode(match));
    ctx.addSecondary(Cf.BY_SLOT, IndexCodecs.slotRefKey(match.createdAt().slot(), ref));
    ctx.addSecondary(Cf.BY_CREATING_TX, fixedKey(ref.txId(), rk));
    ctx.addSecondary(Cf.BY_ADDRESS, variableKey(match.address(), rk));
    Credential pay = Addresses.paymentCredentialOf(match.address());
    if (pay != null) {
      ctx.addSecondary(Cf.BY_PAYMENT_CRED, variableKey(credKey(pay), rk));
    }
    Credential stake = Addresses.stakeCredentialOf(match.address());
    if (stake != null) {
      ctx.addSecondary(Cf.BY_STAKE_CRED, variableKey(credKey(stake), rk));
    }
    for (Map.Entry<AssetId, BigInteger> entry : match.assets().quantities().entrySet()) {
      AssetId asset = entry.getKey();
      ctx.addSecondary(Cf.BY_ASSET, variableKey(assetKey(asset), rk));
      ctx.addSecondary(Cf.BY_POLICY, fixedKey(asset.policyId(), rk));
      if (entry.getValue().signum() > 0) {
        deltas.addHolder(asset, match.address(), entry.getValue());
      }
    }
  }

  private void spendOutput(
      BatchContext ctx,
      BlockAssetDeltas deltas,
      OutputRef ref,
      IndexPoint point,
      byte[] spendingTxId,
      int inputIndex,
      byte[] redeemer)
      throws RocksDBException {
    byte[] rk = refKey(ref);
    if (!ctx.journalsUndo() && !deltas.tracksHolders()) {
      byte[] spend =
          MatchCodec.encodeSpend(new Match.Spend(point, spendingTxId, inputIndex, redeemer));
      ctx.putAssumingAbsent(Cf.SPENT_AT, rk, spend);
      ctx.addSecondary(Cf.BY_SPENDING_TX, fixedKey(spendingTxId, rk));
      return;
    }
    byte[] create = ctx.get(Cf.MATCHES, rk);
    if (create == null || ctx.get(Cf.SPENT_AT, rk) != null) {
      return;
    }
    byte[] spend =
        MatchCodec.encodeSpend(new Match.Spend(point, spendingTxId, inputIndex, redeemer));
    ctx.putAssumingAbsent(Cf.SPENT_AT, rk, spend);
    ctx.addSecondary(Cf.BY_SPENDING_TX, fixedKey(spendingTxId, rk));
    Match match = MatchCodec.decode(create);
    for (Map.Entry<AssetId, BigInteger> entry : match.assets().quantities().entrySet()) {
      if (entry.getValue().signum() > 0) {
        deltas.addHolder(entry.getKey(), match.address(), entry.getValue().negate());
      }
    }
  }

  private void applyMint(
      BatchContext ctx,
      BlockAssetDeltas deltas,
      AssetId asset,
      BigInteger qty,
      long slot,
      byte[] txId)
      throws RocksDBException {
    byte[] key = assetKey(asset);
    deltas.addSupply(asset, qty);
    if (qty.signum() > 0) {
      ctx.putIfAbsent(Cf.ASSET_FIRST_MINT, key, slotKey(slot));
    }
    // Per-event mint history: keyed by length-prefixed assetKey ++ slot ++ txId (unique per event).
    ctx.put(
        Cf.MINT_HISTORY,
        mintHistoryKey(asset, slot, txId),
        encodeMintEvent(new MintEvent(slot, txId, qty)));
  }

  /**
   * Capture this block's positive-mint CIP-25 (label-721) metadata into the {@code ASSET_CIP25} CF,
   * byte-identically to the export's fold oracle: it runs the <em>same</em> {@link
   * AssetMetadataProjection#forEachMintedCip25} extractor and the <em>same</em> {@link
   * Cip25RecordCodec}. It writes through {@code ctx.put} - inside the block's single {@link
   * WriteBatch} - so (a) the CF commits atomically with the tip, and (b) on the volatile {@code
   * apply} path the generic value-restoring journal ({@code UndoOp}) inverts every overwrite on
   * rollback, restoring the prior latest-mint-wins snapshot byte-for-byte (a re-mint that is later
   * rolled back leaves the earlier metadata). {@code ctx.put} (not {@code putIfAbsent}) because
   * CIP-25 is mutable (latest positive mint wins); burns emit nothing (never write). On the settled
   * path {@code ctx} carries no journal ({@code undo == null}), so this writes without journaling -
   * correct, settled history never rolls back per-block.
   *
   * <p>Records are collected in fold order first because {@code forEachMintedCip25}'s consumer
   * cannot propagate the checked {@link RocksDBException} that {@code ctx.put} declares; applying
   * them in that same order preserves the prior-value chain the journal depends on when one block
   * mints the same asset twice.
   */
  private void captureCip25(BatchContext ctx, IngestBlock block) throws RocksDBException {
    List<Map.Entry<AssetId, AssetMetadataProjection.Cip25Record>> mints = new ArrayList<>();
    AssetMetadataProjection.forEachMintedCip25(
        block, (id, record) -> mints.add(Map.entry(id, record)));
    for (Map.Entry<AssetId, AssetMetadataProjection.Cip25Record> e : mints) {
      ctx.put(Cf.ASSET_CIP25, assetKey(e.getKey()), Cip25RecordCodec.encode(e.getValue()));
    }
  }

  @Override
  public synchronized void rollbackTo(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    try {
      while (tip != null && tip.compareTo(target) > 0) {
        rollbackTipOnce();
      }
      if (!target.equals(tip)) {
        throw new IllegalArgumentException(
            "cannot roll back to "
                + target
                + ": not in retained RocksDB history (tip now "
                + tip
                + ")");
      }
    } catch (RocksDBException | IOException e) {
      throw new IllegalStateException("failed to roll back RocksDB index", e);
    }
  }

  @Override
  public synchronized void rollbackToOrigin() {
    try {
      while (tip != null) {
        rollbackTipOnce();
      }
    } catch (RocksDBException | IOException e) {
      throw new IllegalStateException("failed to roll back RocksDB index to origin", e);
    }
  }

  private void rollbackTipOnce() throws RocksDBException, IOException {
    byte[] tipKey = pointKey(tip);
    byte[] orderKey = requireRollbackOrderTail(tipKey);
    byte[] journal = get(Cf.ROLLBACK_JOURNAL, tipKey);
    if (journal == null) {
      throw new IllegalArgumentException(
          "cannot roll back below retained RocksDB history: missing journal for " + tip);
    }
    BlockUndo undo = decodeUndo(journal);
    RollbackOrderState newOrder = removeRollbackOrderTail();
    long newMatchCount = matchCount;
    try (WriteBatch batch = new WriteBatch()) {
      List<UndoOp> ops = undo.ops();
      for (int i = ops.size() - 1; i >= 0; i--) {
        UndoOp op = ops.get(i);
        if (op.previousValue() == null) {
          batch.delete(handle(op.cf()), op.key());
          if (op.cf() == Cf.MATCHES) {
            newMatchCount--;
          }
        } else {
          batch.put(handle(op.cf()), op.key(), op.previousValue());
        }
      }
      if (newMatchCount < 0) {
        throw new IllegalStateException("RocksDB match count became negative during rollback");
      }
      batch.delete(handle(Cf.ROLLBACK_JOURNAL), tipKey);
      batch.delete(handle(Cf.META), orderKey);
      batch.put(handle(Cf.META), META_TIP, encodeNullablePoint(undo.previousTip()));
      batch.put(handle(Cf.META), META_MATCH_COUNT, longBytes(newMatchCount));
      putHolderProjectionMetadata(batch, undo.previousTip(), newMatchCount);
      putRollbackOrderMetadata(batch, newOrder);
      db.write(writeOptions, batch);
    }
    tip = undo.previousTip();
    matchCount = newMatchCount;
    setRollbackOrder(newOrder);
    invalidateLeaderboardCache();
  }

  private void initializeRollbackOrderMetadata() throws RocksDBException, IOException {
    byte[] headBytes = get(Cf.META, META_ROLLBACK_ORDER_HEAD);
    byte[] nextBytes = get(Cf.META, META_ROLLBACK_ORDER_NEXT);
    byte[] countBytes = get(Cf.META, META_ROLLBACK_ORDER_COUNT);
    if (headBytes == null || nextBytes == null || countBytes == null) {
      rebuildRollbackOrderMetadata();
      return;
    }

    long head = decodeMetaLong(headBytes, "rollback order head");
    long next = decodeMetaLong(nextBytes, "rollback order next");
    int count = decodeMetaInt(countBytes, "rollback order count");
    if (head < 0 || next < head || count < 0 || count > maxRollbackDepth || next - head != count) {
      rebuildRollbackOrderMetadata();
      return;
    }
    if (tip == null) {
      if (count != 0) {
        rebuildRollbackOrderMetadata();
        return;
      }
    } else if (count == 0 || !rollbackOrderTailMatches(next, pointKey(tip))) {
      rebuildRollbackOrderMetadata();
      return;
    }

    rollbackOrderHead = head;
    rollbackOrderNext = next;
    rollbackOrderCount = count;
  }

  private void rebuildRollbackOrderMetadata() throws RocksDBException, IOException {
    Deque<byte[]> orderedKeys = new ArrayDeque<>();
    IndexPoint cursor = tip;
    while (cursor != null && orderedKeys.size() < maxRollbackDepth) {
      byte[] key = pointKey(cursor);
      byte[] journal = get(Cf.ROLLBACK_JOURNAL, key);
      if (journal == null) {
        break;
      }
      orderedKeys.addFirst(key);
      cursor = decodeUndo(journal).previousTip();
    }

    try (WriteBatch batch = new WriteBatch()) {
      deleteRollbackOrderMetadata(batch);
      long seq = 0L;
      for (byte[] key : orderedKeys) {
        batch.put(handle(Cf.META), rollbackOrderKey(seq++), key);
      }
      putRollbackOrderMetadata(batch, 0L, seq, orderedKeys.size());
      db.write(writeOptions, batch);
      rollbackOrderHead = 0L;
      rollbackOrderNext = seq;
      rollbackOrderCount = orderedKeys.size();
    }
  }

  private void deleteRollbackOrderMetadata(WriteBatch batch) throws RocksDBException {
    batch.delete(handle(Cf.META), META_ROLLBACK_ORDER_HEAD);
    batch.delete(handle(Cf.META), META_ROLLBACK_ORDER_NEXT);
    batch.delete(handle(Cf.META), META_ROLLBACK_ORDER_COUNT);
    try (RocksIterator it = db.newIterator(handle(Cf.META))) {
      for (it.seek(META_ROLLBACK_ORDER_PREFIX);
          it.isValid() && startsWith(it.key(), META_ROLLBACK_ORDER_PREFIX);
          it.next()) {
        batch.delete(handle(Cf.META), it.key());
      }
      it.status();
    }
  }

  private RollbackOrderState appendRollbackOrder(WriteBatch batch, byte[] journalKey)
      throws RocksDBException {
    long head = rollbackOrderHead;
    long next = rollbackOrderNext + 1L;
    int count = rollbackOrderCount + 1;
    batch.put(handle(Cf.META), rollbackOrderKey(rollbackOrderNext), journalKey);

    if (count > maxRollbackDepth) {
      byte[] expiredOrderKey = rollbackOrderKey(head);
      byte[] expiredJournalKey = get(Cf.META, expiredOrderKey);
      if (expiredJournalKey != null) {
        batch.delete(handle(Cf.ROLLBACK_JOURNAL), expiredJournalKey);
      }
      batch.delete(handle(Cf.META), expiredOrderKey);
      head++;
      count--;
    }

    RollbackOrderState state = new RollbackOrderState(head, next, count);
    putRollbackOrderMetadata(batch, state);
    return state;
  }

  private byte[] requireRollbackOrderTail(byte[] expectedTipKey) throws RocksDBException {
    if (rollbackOrderCount <= 0) {
      throw new IllegalArgumentException(
          "cannot roll back below retained RocksDB history: no retained rollback order for " + tip);
    }
    long tail = rollbackOrderNext - 1L;
    byte[] orderKey = rollbackOrderKey(tail);
    byte[] actualTipKey = get(Cf.META, orderKey);
    if (actualTipKey == null || !Arrays.equals(actualTipKey, expectedTipKey)) {
      throw new IllegalStateException("RocksDB rollback order metadata is inconsistent for " + tip);
    }
    return orderKey;
  }

  private RollbackOrderState removeRollbackOrderTail() {
    long next = rollbackOrderNext - 1L;
    int count = rollbackOrderCount - 1;
    long head = count == 0 ? next : rollbackOrderHead;
    return new RollbackOrderState(head, next, count);
  }

  private boolean rollbackOrderTailMatches(long next, byte[] expectedTipKey)
      throws RocksDBException {
    byte[] actualTipKey = get(Cf.META, rollbackOrderKey(next - 1L));
    return actualTipKey != null && Arrays.equals(actualTipKey, expectedTipKey);
  }

  private void putRollbackOrderMetadata(WriteBatch batch, RollbackOrderState state)
      throws RocksDBException {
    putRollbackOrderMetadata(batch, state.head(), state.next(), state.count());
  }

  private void putRollbackOrderMetadata(WriteBatch batch, long head, long next, int count)
      throws RocksDBException {
    batch.put(handle(Cf.META), META_ROLLBACK_ORDER_HEAD, longBytes(head));
    batch.put(handle(Cf.META), META_ROLLBACK_ORDER_NEXT, longBytes(next));
    batch.put(handle(Cf.META), META_ROLLBACK_ORDER_COUNT, intBytes(count));
  }

  private void setRollbackOrder(RollbackOrderState state) {
    rollbackOrderHead = state.head();
    rollbackOrderNext = state.next();
    rollbackOrderCount = state.count();
  }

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
  public synchronized List<MintEvent> assetMintHistory(AssetId asset) {
    List<MintEvent> out = new ArrayList<>();
    for (byte[] value : scanValues(Cf.MINT_HISTORY, variablePrefix(assetKey(asset)))) {
      out.add(decodeMintEvent(value));
    }
    out.sort(Comparator.comparingLong(MintEvent::slot));
    return out;
  }

  @Override
  public synchronized List<AccountUpdate> accountUpdates(Credential stake) {
    List<AccountUpdate> out = new ArrayList<>();
    for (byte[] value : scanValues(Cf.ACCOUNT_UPDATES, variablePrefix(credKey(stake)))) {
      out.add(decodeAccountUpdate(value));
    }
    out.sort(Comparator.comparingLong(AccountUpdate::slot));
    return out;
  }

  @Override
  public synchronized List<Match> outputsBySlotRange(
      long fromSlot, long toSlot, byte[] after, int limit) {
    // Range-scan BY_SLOT (keys = slotRefKey, sorted by slot then ref); resolve in iteration order
    // (NOT resolve(), which re-sorts by MATCH_ORDER and would break the (slot, ref) page order).
    List<Match> out = new ArrayList<>();
    byte[] start = after != null ? after : slotKey(fromSlot);
    try (RocksIterator it = db.newIterator(handle(Cf.BY_SLOT))) {
      for (it.seek(start); it.isValid() && out.size() < limit; it.next()) {
        byte[] k = it.key();
        long slot = readLong(k, 0);
        if (slot < fromSlot) {
          continue;
        }
        if (slot >= toSlot) {
          break;
        }
        if (after != null && java.util.Arrays.compareUnsigned(k, after) <= 0) {
          continue;
        }
        getMatch(IndexCodecs.refFromSlotRefKey(k)).ifPresent(out::add);
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to range-scan BY_SLOT", e);
    }
    return out;
  }

  @Override
  public synchronized List<BlockProtoCount> blockProtocols(long fromSlot, long toSlot) {
    java.util.Map<Long, long[]> counts = new java.util.TreeMap<>();
    try (RocksIterator it = db.newIterator(handle(Cf.BLOCK_PROTO))) {
      for (it.seek(slotKey(fromSlot)); it.isValid(); it.next()) {
        if (readLong(it.key(), 0) >= toSlot) {
          break;
        }
        int major = IndexCodecs.protoMajor(it.value());
        int minor = IndexCodecs.protoMinor(it.value());
        counts
            .computeIfAbsent((((long) major) << 32) | (minor & 0xffffffffL), k -> new long[1])[0]++;
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to range-scan BLOCK_PROTO", e);
    }
    List<BlockProtoCount> out = new ArrayList<>();
    counts.forEach(
        (packed, cnt) ->
            out.add(new BlockProtoCount((int) (packed >> 32), (int) (long) packed, cnt[0])));
    return out;
  }

  @Override
  public synchronized void forEachMetadata(java.util.function.Consumer<MetadataEntry> consumer) {
    for (byte[] value : scanValues(Cf.METADATA_BY_SLOT)) {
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

  @Override
  public synchronized OptionalLong assetFirstMintSlot(AssetId asset) {
    try {
      byte[] bytes = get(Cf.ASSET_FIRST_MINT, assetKey(asset));
      return bytes == null ? OptionalLong.empty() : OptionalLong.of(readLong(bytes, 0));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB first mint", e);
    }
  }

  /**
   * The asset's latest positive-mint CIP-25 record from the maintained {@code ASSET_CIP25} CF, or
   * empty if unindexed - the live-writer read of the same CF {@link RocksDbReadView#cip25Record}
   * serves the export. Decoded via the shared {@link Cip25RecordCodec}.
   */
  public synchronized Optional<AssetMetadataProjection.Cip25Record> cip25Record(AssetId asset) {
    try {
      byte[] bytes = get(Cf.ASSET_CIP25, assetKey(asset));
      return bytes == null ? Optional.empty() : Optional.of(Cip25RecordCodec.decode(bytes));
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB CIP-25 record", e);
    }
  }

  private long assetHolderCount(AssetId asset) {
    try {
      byte[] bytes = get(Cf.ASSET_HOLDER_COUNT, assetKey(asset));
      return bytes == null ? 0L : readLong(bytes, 0);
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to query RocksDB holder count", e);
    }
  }

  @Override
  public synchronized List<AssetId> mintedAssets() {
    List<AssetId> out = new ArrayList<>();
    try (ReadOptions options = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(Cf.ASSET_SUPPLY), options)) {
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
  public synchronized List<byte[]> pageDistinctAddresses(byte[] after, int limit) {
    return pageDistinctVariableKeys(Cf.BY_ADDRESS, after, limit);
  }

  @Override
  public synchronized List<byte[]> pageDistinctStakeCredKeys(byte[] after, int limit) {
    return pageDistinctVariableKeys(Cf.BY_STAKE_CRED, after, limit);
  }

  /**
   * One sorted page of distinct {@code variableKey([len][orig][rk])} prefixes, &gt; {@code after}.
   * The CF order is length-prefixed, not lexicographic on {@code orig}, so to return the canonical
   * (lexicographic-on-orig) page this collects the distinct prefixes into a sorted set then takes
   * the page. <b>Not mainnet-scale</b> (the set holds every distinct key) — RocksDb is the optional
   * follow-on backend (ADR-0023); the production OffHeap path streams instead.
   */
  private List<byte[]> pageDistinctVariableKeys(Cf c, byte[] after, int limit) {
    java.util.TreeSet<byte[]> distinct = new java.util.TreeSet<>(java.util.Arrays::compareUnsigned);
    try (RocksIterator it = db.newIterator(handle(c))) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        byte[] orig = originalFromVariableKey(it.key());
        if (after == null || java.util.Arrays.compareUnsigned(orig, after) > 0) {
          distinct.add(orig);
        }
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to page RocksDB distinct keys", e);
    }
    return distinct.stream().limit(limit).toList();
  }

  /** Recover {@code orig} from a {@code variableKey} = {@code [len:4][orig:len][rk]}. */
  private static byte[] originalFromVariableKey(byte[] key) {
    int len = ByteBuffer.wrap(key, 0, Integer.BYTES).getInt();
    return java.util.Arrays.copyOfRange(key, Integer.BYTES, Integer.BYTES + len);
  }

  @Override
  public synchronized List<Match> allMatches() {
    List<Match> out = new ArrayList<>();
    try (ReadOptions options = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(Cf.MATCHES), options)) {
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

  @Override
  public synchronized List<AssetAnalytics.RankedToken> leaderboard(
      AssetAnalytics.Ranking ranking, int limit) {
    if (limit <= 0) {
      return List.of();
    }
    return switch (ranking) {
      case TOP_SUPPLY -> leaderboardPrefix(topSupplyLeaderboard(limit), limit);
      case NEWEST -> leaderboardPrefix(newestLeaderboard(limit), limit);
      case MOST_HOLDERS -> leaderboardPrefix(mostHoldersLeaderboard(limit), limit);
    };
  }

  private List<AssetAnalytics.RankedToken> topSupplyLeaderboard(int limit) {
    LeaderboardCache cache = topSupplyCache;
    if (cache != null && cache.capacity() >= limit) {
      return cache.rows();
    }
    synchronized (this) {
      cache = topSupplyCache;
      if (cache != null && cache.capacity() >= limit) {
        return cache.rows();
      }
      int capacity = Math.max(limit, DEFAULT_LEADERBOARD_CACHE_LIMIT);
      List<AssetAnalytics.RankedToken> rows = buildTopSupplyLeaderboard(capacity);
      topSupplyCache = new LeaderboardCache(capacity, rows);
      return rows;
    }
  }

  private List<AssetAnalytics.RankedToken> newestLeaderboard(int limit) {
    LeaderboardCache cache = newestCache;
    if (cache != null && cache.capacity() >= limit) {
      return cache.rows();
    }
    synchronized (this) {
      cache = newestCache;
      if (cache != null && cache.capacity() >= limit) {
        return cache.rows();
      }
      int capacity = Math.max(limit, DEFAULT_LEADERBOARD_CACHE_LIMIT);
      List<AssetAnalytics.RankedToken> rows = buildNewestLeaderboard(capacity);
      newestCache = new LeaderboardCache(capacity, rows);
      return rows;
    }
  }

  private List<AssetAnalytics.RankedToken> mostHoldersLeaderboard(int limit) {
    LeaderboardCache cache = mostHoldersCache;
    if (cache != null && cache.capacity() >= limit) {
      return cache.rows();
    }
    synchronized (this) {
      cache = mostHoldersCache;
      if (cache != null && cache.capacity() >= limit) {
        return cache.rows();
      }
      int capacity = Math.max(limit, DEFAULT_LEADERBOARD_CACHE_LIMIT);
      List<AssetAnalytics.RankedToken> rows = buildMostHoldersLeaderboard(capacity);
      mostHoldersCache = new LeaderboardCache(capacity, rows);
      return rows;
    }
  }

  private List<AssetAnalytics.RankedToken> buildTopSupplyLeaderboard(int limit) {
    leaderboardRebuilds.incrementAndGet();
    PriorityQueue<AssetSupply> heap = new PriorityQueue<>(ASSET_SUPPLY_ASC);
    try (ReadOptions options = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(Cf.ASSET_SUPPLY), options)) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        BigInteger supply = new BigInteger(it.value());
        if (supply.signum() <= 0) {
          continue;
        }
        heap.add(new AssetSupply(assetIdFromKey(it.key()), supply));
        if (heap.size() > limit) {
          heap.poll();
        }
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to build RocksDB top-supply leaderboard", e);
    }
    return heap.stream()
        .sorted(ASSET_SUPPLY_ASC.reversed())
        .map(row -> rankedToken(row.asset()))
        .toList();
  }

  private List<AssetAnalytics.RankedToken> buildNewestLeaderboard(int limit) {
    leaderboardRebuilds.incrementAndGet();
    PriorityQueue<AssetMint> heap = new PriorityQueue<>(ASSET_MINT_ASC);
    try (ReadOptions options = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(Cf.ASSET_FIRST_MINT), options)) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        AssetId asset = assetIdFromKey(it.key());
        if (assetSupply(asset).signum() <= 0) {
          continue;
        }
        heap.add(new AssetMint(asset, readLong(it.value(), 0)));
        if (heap.size() > limit) {
          heap.poll();
        }
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to build RocksDB newest leaderboard", e);
    }
    return heap.stream()
        .sorted(ASSET_MINT_ASC.reversed())
        .map(row -> rankedToken(row.asset()))
        .toList();
  }

  private List<AssetAnalytics.RankedToken> buildMostHoldersLeaderboard(int limit) {
    leaderboardRebuilds.incrementAndGet();
    PriorityQueue<AssetHolderCount> heap = new PriorityQueue<>(ASSET_HOLDER_COUNT_ASC);
    try (ReadOptions options = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(Cf.ASSET_HOLDER_COUNT), options)) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        long holders = readLong(it.value(), 0);
        if (holders <= 0) {
          continue;
        }
        heap.add(new AssetHolderCount(assetIdFromKey(it.key()), holders));
        if (heap.size() > limit) {
          heap.poll();
        }
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to build RocksDB holder-count leaderboard", e);
    }
    return heap.stream()
        .sorted(ASSET_HOLDER_COUNT_ASC.reversed())
        .map(row -> rankedToken(row.asset()))
        .toList();
  }

  private AssetAnalytics.RankedToken rankedToken(AssetId asset) {
    return new AssetAnalytics.RankedToken(
        asset,
        com.zw3rk.bean.index.cnt.AssetFingerprint.of(asset),
        assetSupply(asset),
        Math.toIntExact(assetHolderCount(asset)),
        assetFirstMintSlot(asset));
  }

  private static List<AssetAnalytics.RankedToken> leaderboardPrefix(
      List<AssetAnalytics.RankedToken> rows, int limit) {
    return rows.size() <= limit ? rows : List.copyOf(rows.subList(0, limit));
  }

  private void invalidateLeaderboardCache() {
    topSupplyCache = null;
    newestCache = null;
    mostHoldersCache = null;
  }

  /** Total full leaderboard rebuilds (full-CF scans) since open. Visible for tests / metrics. */
  long leaderboardRebuildCount() {
    return leaderboardRebuilds.get();
  }

  private void warmLeaderboardCaches() {
    if (matchCount == 0) {
      topSupplyCache = new LeaderboardCache(DEFAULT_LEADERBOARD_CACHE_LIMIT, List.of());
      newestCache = new LeaderboardCache(DEFAULT_LEADERBOARD_CACHE_LIMIT, List.of());
      mostHoldersCache = new LeaderboardCache(DEFAULT_LEADERBOARD_CACHE_LIMIT, List.of());
      return;
    }
    topSupplyLeaderboard(DEFAULT_LEADERBOARD_CACHE_LIMIT);
    newestLeaderboard(DEFAULT_LEADERBOARD_CACHE_LIMIT);
    mostHoldersLeaderboard(DEFAULT_LEADERBOARD_CACHE_LIMIT);
  }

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
    try (BoundedReadOptions options = BoundedReadOptions.forPrefix(prefix, true);
        RocksIterator it = db.newIterator(handle(c), options.readOptions())) {
      for (it.seek(prefix); it.isValid() && startsWith(it.key(), prefix); it.next()) {
        byte[] key = it.key();
        refs.add(
            refFromKey(
                java.util.Arrays.copyOfRange(key, key.length - OUTPUT_REF_KEY_BYTES, key.length)));
      }
      it.status();
    } catch (RocksDBException e) {
      throw new IllegalStateException("failed to scan RocksDB secondary index " + c, e);
    }
    return refs;
  }

  private List<byte[]> scanValues(Cf c) {
    return scanValues(c, null);
  }

  private List<byte[]> scanValues(Cf c, byte[] prefix) {
    List<byte[]> values = new ArrayList<>();
    try (BoundedReadOptions options =
            prefix == null ? null : BoundedReadOptions.forPrefix(prefix, true);
        RocksIterator it =
            options == null
                ? db.newIterator(handle(c))
                : db.newIterator(handle(c), options.readOptions())) {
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
    }
    return values;
  }

  private long countKeys(Cf c) throws RocksDBException {
    long count = 0L;
    try (ReadOptions options = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(c), options)) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        count++;
      }
      it.status();
    }
    return count;
  }

  private void rebuildSupplyProjection() throws RocksDBException {
    clearColumnFamily(Cf.ASSET_SUPPLY);
    Map<AssetId, BigInteger> totals = new HashMap<>();
    try (ReadOptions options = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(Cf.MINT_HISTORY), options)) {
      for (it.seekToFirst(); it.isValid(); it.next()) {
        AssetId asset = assetIdFromKey(originalFromVariableKey(it.key()));
        MintEvent event = decodeMintEvent(it.value());
        totals.merge(asset, event.quantity(), BigInteger::add);
      }
      it.status();
    }
    try (WriteBatch batch = new WriteBatch()) {
      int ops = 0;
      for (Map.Entry<AssetId, BigInteger> entry : totals.entrySet()) {
        batch.put(
            handle(Cf.ASSET_SUPPLY), assetKey(entry.getKey()), entry.getValue().toByteArray());
        if (++ops >= MIGRATION_BATCH_OPS) {
          db.write(writeOptions, batch);
          batch.clear();
          ops = 0;
        }
      }
      if (ops > 0) {
        db.write(writeOptions, batch);
      }
    }
  }

  private void rebuildHolderProjection() throws RocksDBException {
    clearColumnFamily(Cf.ASSET_ADDRESS_QTY);
    clearColumnFamily(Cf.ASSET_HOLDER_COUNT);
    Map<ByteKey, HolderTotal> holders = new HashMap<>();
    try (ReadOptions options = new ReadOptions().setFillCache(false);
        RocksIterator matches = db.newIterator(handle(Cf.MATCHES), options);
        RocksIterator spent = db.newIterator(handle(Cf.SPENT_AT), options)) {
      spent.seekToFirst();
      for (matches.seekToFirst(); matches.isValid(); matches.next()) {
        byte[] matchKey = matches.key();
        while (spent.isValid() && compareUnsigned(spent.key(), matchKey) < 0) {
          spent.next();
        }
        if (spent.isValid() && Arrays.equals(spent.key(), matchKey)) {
          continue;
        }
        Match match = MatchCodec.decode(matches.value());
        for (Map.Entry<AssetId, BigInteger> entry : match.assets().quantities().entrySet()) {
          if (entry.getValue().signum() > 0) {
            addHolderTotal(holders, entry.getKey(), match.address(), entry.getValue());
          }
        }
      }
      matches.status();
      spent.status();
    }
    writeHolderProjection(holders);
  }

  private void addHolderTotal(
      Map<ByteKey, HolderTotal> holders, AssetId asset, byte[] address, BigInteger quantity) {
    byte[] addressKey = assetAddressKey(asset, address);
    ByteKey key = new ByteKey(addressKey);
    holders.compute(
        key,
        (ignored, existing) -> {
          BigInteger next = existing == null ? quantity : existing.quantity().add(quantity);
          return next.signum() == 0 ? null : new HolderTotal(asset, addressKey, next);
        });
  }

  private void writeHolderProjection(Map<ByteKey, HolderTotal> holders) throws RocksDBException {
    Map<AssetId, Long> holderCounts = new HashMap<>();
    try (WriteBatch batch = new WriteBatch()) {
      int ops = 0;
      for (HolderTotal holder : holders.values()) {
        batch.put(
            handle(Cf.ASSET_ADDRESS_QTY), holder.addressKey(), holder.quantity().toByteArray());
        holderCounts.merge(holder.asset(), 1L, Long::sum);
        if (++ops >= MIGRATION_BATCH_OPS) {
          db.write(writeOptions, batch);
          batch.clear();
          ops = 0;
        }
      }
      for (Map.Entry<AssetId, Long> entry : holderCounts.entrySet()) {
        batch.put(
            handle(Cf.ASSET_HOLDER_COUNT), assetKey(entry.getKey()), longBytes(entry.getValue()));
        if (++ops >= MIGRATION_BATCH_OPS) {
          db.write(writeOptions, batch);
          batch.clear();
          ops = 0;
        }
      }
      if (ops > 0) {
        db.write(writeOptions, batch);
      }
    }
  }

  private void clearColumnFamily(Cf c) throws RocksDBException {
    try (ReadOptions options = new ReadOptions().setFillCache(false);
        RocksIterator it = db.newIterator(handle(c), options);
        WriteBatch batch = new WriteBatch()) {
      int ops = 0;
      for (it.seekToFirst(); it.isValid(); it.next()) {
        batch.delete(handle(c), it.key());
        if (++ops >= MIGRATION_BATCH_OPS) {
          db.write(writeOptions, batch);
          batch.clear();
          ops = 0;
        }
      }
      it.status();
      if (ops > 0) {
        db.write(writeOptions, batch);
      }
    }
  }

  private byte[] get(Cf c, byte[] key) throws RocksDBException {
    ensureOpen();
    return db.get(handle(c), key);
  }

  private ColumnFamilyHandle handle(Cf c) {
    ensureOpen();
    return cf.get(c);
  }

  /** Mint-history multimap key: length-prefixed assetKey ++ slot ++ txId (unique + ordered). */
  private static byte[] mintHistoryKey(AssetId asset, long slot, byte[] txId) {
    byte[] prefix = variablePrefix(assetKey(asset));
    return ByteBuffer.allocate(prefix.length + Long.BYTES + txId.length)
        .put(prefix)
        .putLong(slot)
        .put(txId)
        .array();
  }

  /**
   * Account-update key: length-prefixed credKey ++ slot ++ txId ++ type (type disambiguates
   * RegDeleg).
   */
  private static byte[] accountUpdateKey(Credential stake, long slot, byte[] txId, byte type) {
    byte[] prefix = variablePrefix(credKey(stake));
    return ByteBuffer.allocate(prefix.length + Long.BYTES + txId.length + 1)
        .put(prefix)
        .putLong(slot)
        .put(txId)
        .put(type)
        .array();
  }

  private static byte[] metadataKey(long slot, MetadataEntry entry) {
    byte[] tx = entry.txId().getBytes(StandardCharsets.UTF_8);
    return ByteBuffer.allocate(Long.BYTES + tx.length).putLong(slot).put(tx).array();
  }

  private static byte[] fixedKey(byte[] prefix, byte[] rk) {
    byte[] key = new byte[prefix.length + rk.length];
    System.arraycopy(prefix, 0, key, 0, prefix.length);
    System.arraycopy(rk, 0, key, prefix.length, rk.length);
    return key;
  }

  private static byte[] variablePrefix(byte[] prefix) {
    return ByteBuffer.allocate(Integer.BYTES + prefix.length)
        .putInt(prefix.length)
        .put(prefix)
        .array();
  }

  private static byte[] variableKey(byte[] prefix, byte[] rk) {
    byte[] p = variablePrefix(prefix);
    return fixedKey(p, rk);
  }

  private static byte[] assetAddressKey(AssetId asset, byte[] address) {
    return variableKey(assetKey(asset), address);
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

  private static long configuredBlockCacheBytes() {
    String configured =
        System.getProperty(
            "bean.index.rocksdb.blockCacheMb", System.getenv("BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB"));
    if (configured == null || configured.isBlank()) {
      return DEFAULT_BLOCK_CACHE_BYTES;
    }
    return Tuning.blockCacheMb(Long.parseLong(configured.trim())).blockCacheBytes();
  }

  private static double millis(long nanos) {
    return nanos / 1_000_000.0;
  }

  private static int compareAssetId(AssetId a, AssetId b) {
    int policy = compareUnsigned(a.policyId(), b.policyId());
    return policy != 0 ? policy : compareUnsigned(a.assetName(), b.assetName());
  }

  private static int compareUnsigned(byte[] a, byte[] b) {
    int n = Math.min(a.length, b.length);
    for (int i = 0; i < n; i++) {
      int cmp = Integer.compare(a[i] & 0xff, b[i] & 0xff);
      if (cmp != 0) {
        return cmp;
      }
    }
    return Integer.compare(a.length, b.length);
  }

  private static byte[] pointKey(IndexPoint point) {
    return ByteBuffer.allocate(Long.BYTES + IndexPoint.HASH_LEN)
        .putLong(point.slot())
        .put(point.hash())
        .array();
  }

  private static byte[] rollbackOrderKey(long sequence) {
    return ByteBuffer.allocate(META_ROLLBACK_ORDER_PREFIX.length + Long.BYTES)
        .put(META_ROLLBACK_ORDER_PREFIX)
        .putLong(sequence)
        .array();
  }

  private static byte[] encodeNullablePoint(IndexPoint point) {
    if (point == null) {
      return new byte[] {0};
    }
    return ByteBuffer.allocate(1 + Long.BYTES + Integer.BYTES + IndexPoint.HASH_LEN)
        .put((byte) 1)
        .putLong(point.slot())
        .putInt(IndexPoint.HASH_LEN)
        .put(point.hash())
        .array();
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

  private static byte[] encodeUndo(BlockUndo undo) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bytes)) {
      writeBytes(out, encodeNullablePoint(undo.previousTip()));
      out.writeInt(undo.ops().size());
      for (UndoOp op : undo.ops()) {
        out.writeInt(op.cf().ordinal());
        writeBytes(out, op.key());
        writeBytes(out, op.previousValue());
      }
    }
    return bytes.toByteArray();
  }

  private static BlockUndo decodeUndo(byte[] bytes) throws IOException {
    try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(bytes))) {
      BlockUndo undo = new BlockUndo(decodeNullablePoint(readBytes(in)));
      int count = in.readInt();
      for (int i = 0; i < count; i++) {
        Cf c = Cf.values()[in.readInt()];
        byte[] key = readBytes(in);
        byte[] value = readBytes(in);
        undo.add(new UndoOp(c, key, value));
      }
      return undo;
    }
  }

  private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
    if (bytes == null) {
      out.writeInt(-1);
    } else {
      out.writeInt(bytes.length);
      out.write(bytes);
    }
  }

  private static byte[] readBytes(DataInputStream in) throws IOException {
    int length = in.readInt();
    if (length < 0) {
      return null;
    }
    byte[] bytes = new byte[length];
    in.readFully(bytes);
    return bytes;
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

  private static byte[] intBytes(int value) {
    return ByteBuffer.allocate(Integer.BYTES).putInt(value).array();
  }

  private static byte[] longBytes(long value) {
    return ByteBuffer.allocate(Long.BYTES).putLong(value).array();
  }

  private static int decodeMetaInt(byte[] bytes, String label) {
    if (bytes.length != Integer.BYTES) {
      throw new IllegalStateException(label + " has invalid length " + bytes.length);
    }
    return ByteBuffer.wrap(bytes).getInt();
  }

  private static long decodeMetaLong(byte[] bytes, String label) {
    if (bytes.length != Long.BYTES) {
      throw new IllegalStateException(label + " has invalid length " + bytes.length);
    }
    return ByteBuffer.wrap(bytes).getLong();
  }

  private static byte[] utf8(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  @Override
  public synchronized void close() {
    if (closed) {
      return;
    }
    closed = true;
    // Crash-safe close under the same monitor every other public method holds, so close cannot free
    // the native column-family handles / DB while another call is in flight (the use-after-close
    // fix): flush the WAL + column families before releasing handles so a persisted holder/supply
    // projection is durable on the next open (origin's projection-persistence).
    RuntimeException failure = null;
    try {
      finalizeRocksDb();
    } catch (RocksDBException e) {
      failure = new IllegalStateException("failed to finalize RocksDB index before close", e);
    } finally {
      closeOpenHandles();
      db.close();
      closeOptions();
    }
    if (failure != null) {
      throw failure;
    }
  }

  private void finalizeRocksDb() throws RocksDBException {
    db.flushWal(true);
    db.syncWal();
    try (FlushOptions flushOptions = new FlushOptions().setWaitForFlush(true)) {
      flushOptions.setAllowWriteStall(true);
      db.flush(flushOptions, handles);
    }
  }

  /**
   * Create a frozen, independently-openable RocksDB <em>checkpoint</em> of this live store at
   * {@code targetDir} (ADR-0039 §5.2, the frozen-tip diff path). A checkpoint is a cheap
   * hard-linked snapshot ({@link org.rocksdb.Checkpoint#createCheckpoint}). Only the live primary
   * handle can freeze the store's <b>current, consistent</b> tip: it flushes the WAL + memtable
   * into SSTs first, then snapshots, under the same monitor as {@link #apply}. A {@code
   * openAsSecondary} / {@code openReadOnly} follower can <em>also</em> call {@code
   * createCheckpoint} in {@code rocksdbjni:10.10.1}, but its snapshot is flush-bounded (a secondary
   * cannot see the primary's unflushed tip) or races primary compaction (read-only), so it cannot
   * capture a comparable tip — verified by {@code RocksDbCheckpointTriggerTest}. Because the
   * serving node holds the exclusive single-writer lock (ADR-0037 §Forces), the export process
   * cannot snapshot the current tip itself; this is the <b>node-side trigger</b> that lets it: the
   * node freezes a comparable tip here, then the export opens the checkpoint dir read-only via
   * {@link RocksDbReadView#openCheckpoint} with no lock conflict.
   *
   * <p>Guarded to be safe on a live writer: it runs under the same monitor as {@link #apply} (no
   * concurrent write races the snapshot), flushes the WAL + memtables into SSTs first so the
   * checkpoint captures a <em>current, consistent</em> tip, and is bounded (a single flush + a
   * hard-link pass, no full copy when {@code targetDir} is on the store's filesystem). {@code
   * targetDir} must NOT already exist — RocksDB creates the checkpoint directory atomically — and
   * its parent is created if missing. Returns {@code targetDir}.
   */
  public synchronized Path checkpoint(Path targetDir) throws IOException {
    ensureOpen();
    Objects.requireNonNull(targetDir, "targetDir");
    if (Files.exists(targetDir)) {
      throw new IOException("RocksDB checkpoint target already exists: " + targetDir);
    }
    Path parent = targetDir.toAbsolutePath().getParent();
    if (parent != null) {
      Files.createDirectories(parent);
    }
    try {
      // Fold the WAL + memtables into SSTs so the snapshot is a consistent, current frozen tip
      // (not a stale flushed-manifest view). Bounded: waitForFlush, then a hard-link pass.
      finalizeRocksDb();
      try (Checkpoint checkpoint = Checkpoint.create(db)) {
        checkpoint.createCheckpoint(targetDir.toString());
      }
    } catch (RocksDBException e) {
      throw new IOException("failed to create RocksDB checkpoint at " + targetDir, e);
    }
    System.out.println("[bean-index] RocksDB checkpoint created at " + targetDir + " tip=" + tip);
    return targetDir;
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("RocksDB index is closed");
    }
  }

  private void closeOptions() {
    writeOptions.close();
    cfOptions.close();
    dbOptions.close();
    bloomFilter.close();
    blockCache.close();
  }

  private void closeOpenHandles() {
    for (ColumnFamilyHandle handle : handles) {
      handle.close();
    }
  }

  private static final Comparator<Match> MATCH_ORDER =
      Comparator.comparing(Match::createdAt).thenComparing(Match::ref);
  private static final Comparator<AssetSupply> ASSET_SUPPLY_ASC =
      Comparator.comparing(AssetSupply::supply)
          .thenComparing(AssetSupply::asset, RocksDbIndex::compareAssetId);
  private static final Comparator<AssetMint> ASSET_MINT_ASC =
      Comparator.comparingLong(AssetMint::slot)
          .thenComparing(AssetMint::asset, RocksDbIndex::compareAssetId);
  private static final Comparator<AssetHolderCount> ASSET_HOLDER_COUNT_ASC =
      Comparator.comparingLong(AssetHolderCount::holders)
          .thenComparing(AssetHolderCount::asset, RocksDbIndex::compareAssetId);

  private static final class BoundedReadOptions implements AutoCloseable {
    private final ReadOptions readOptions;
    private final Slice upperBound;

    private static BoundedReadOptions forPrefix(byte[] prefix, boolean fillCache) {
      byte[] upper = prefixUpperBound(prefix);
      return new BoundedReadOptions(fillCache, upper == null ? null : new Slice(upper));
    }

    private BoundedReadOptions(boolean fillCache, Slice upperBound) {
      this.readOptions = new ReadOptions().setFillCache(fillCache);
      this.upperBound = upperBound;
      if (upperBound != null) {
        readOptions.setIterateUpperBound(upperBound);
      }
    }

    private ReadOptions readOptions() {
      return readOptions;
    }

    @Override
    public void close() {
      readOptions.close();
      if (upperBound != null) {
        upperBound.close();
      }
    }
  }

  private record LeaderboardCache(int capacity, List<AssetAnalytics.RankedToken> rows) {
    private LeaderboardCache {
      rows = List.copyOf(rows);
    }
  }

  private record AssetSupply(AssetId asset, BigInteger supply) {}

  private record AssetMint(AssetId asset, long slot) {}

  private record AssetHolderCount(AssetId asset, long holders) {}

  private record HolderTotal(AssetId asset, byte[] addressKey, BigInteger quantity) {
    private HolderTotal {
      addressKey = addressKey.clone();
    }

    @Override
    public byte[] addressKey() {
      return addressKey.clone();
    }
  }

  private record MetadataTimings(
      long metadataNanos,
      long rollbackOrderNanos,
      long matchCountNanos,
      long supplyProjectionNanos,
      long holderProjectionNanos,
      long leaderboardWarmNanos,
      boolean supplyProjectionRebuilt,
      boolean holderProjectionRebuilt) {

    private StartupTimings toStartupTimings(long rocksDbOpenNanos, long totalOpenNanos) {
      return new StartupTimings(
          rocksDbOpenNanos,
          metadataNanos,
          rollbackOrderNanos,
          matchCountNanos,
          supplyProjectionNanos,
          holderProjectionNanos,
          leaderboardWarmNanos,
          totalOpenNanos,
          supplyProjectionRebuilt,
          holderProjectionRebuilt);
    }
  }

  private final class BatchContext {
    private final WriteBatch batch;
    private final BlockUndo undo;
    private final Map<Cf, Map<ByteKey, PendingValue>> pending = new EnumMap<>(Cf.class);

    private BatchContext(WriteBatch batch, BlockUndo undo) {
      this.batch = batch;
      this.undo = undo;
    }

    private byte[] get(Cf c, byte[] key) throws RocksDBException {
      PendingValue value = pending.getOrDefault(c, Map.of()).get(new ByteKey(key));
      if (value != null) {
        return value.value();
      }
      return RocksDbIndex.this.get(c, key);
    }

    private void putIfAbsent(Cf c, byte[] key, byte[] value) throws RocksDBException {
      if (get(c, key) == null) {
        putAssumingAbsent(c, key, value);
      }
    }

    private void putAssumingAbsent(Cf c, byte[] key, byte[] value) throws RocksDBException {
      if (undo != null) {
        undo.add(new UndoOp(c, key, get(c, key)));
      }
      batch.put(handle(c), key, value);
      remember(c, key, PendingValue.of(value));
    }

    private void put(Cf c, byte[] key, byte[] value) throws RocksDBException {
      if (undo != null) {
        undo.add(new UndoOp(c, key, get(c, key)));
      }
      batch.put(handle(c), key, value);
      remember(c, key, PendingValue.of(value));
    }

    private void delete(Cf c, byte[] key) throws RocksDBException {
      if (undo != null) {
        undo.add(new UndoOp(c, key, get(c, key)));
      }
      batch.delete(handle(c), key);
      remember(c, key, PendingValue.deleted());
    }

    private void addSecondary(Cf c, byte[] key) throws RocksDBException {
      putAssumingAbsent(c, key, EMPTY);
    }

    private boolean journalsUndo() {
      return undo != null;
    }

    private void remember(Cf c, byte[] key, PendingValue value) {
      pending.computeIfAbsent(c, ignored -> new HashMap<>()).put(new ByteKey(key), value);
    }
  }

  private static final class PendingValue {
    private final byte[] value;

    private PendingValue(byte[] value) {
      this.value = value;
    }

    private static PendingValue of(byte[] value) {
      return new PendingValue(value.clone());
    }

    private static PendingValue deleted() {
      return new PendingValue(null);
    }

    private byte[] value() {
      return value == null ? null : value.clone();
    }
  }

  private final class BlockAssetDeltas {
    private final Map<AssetId, BigInteger> supply = new HashMap<>();
    private final Map<ByteKey, HolderDelta> holders = new HashMap<>();

    private void addSupply(AssetId asset, BigInteger delta) {
      if (delta.signum() != 0) {
        supply.merge(asset, delta, BigInteger::add);
      }
    }

    private BlockAssetDeltas() {
      this(true);
    }

    private BlockAssetDeltas(boolean trackHolders) {
      this.trackHolders = trackHolders;
    }

    private final boolean trackHolders;

    // Per-ranking "did this block change the leaderboard's underlying data?" signals (Step 2), used
    // to invalidate only the affected cache(s) instead of all three on every block. Correct, not
    // staleness-based: a cache is dropped exactly when its source data moved.
    private boolean newFirstMint; // a brand-new asset was first-minted -> NEWEST changed
    private boolean holderCountChanged; // some asset's holder count crossed 0<->positive

    private boolean tracksHolders() {
      return trackHolders;
    }

    /** Any supply mint/burn this block -> TOP_SUPPLY may have changed. */
    private boolean supplyChanged() {
      return !supply.isEmpty();
    }

    private boolean newFirstMint() {
      return newFirstMint;
    }

    private boolean holderCountChanged() {
      return holderCountChanged;
    }

    private void addHolder(AssetId asset, byte[] address, BigInteger delta) {
      if (!trackHolders) {
        return;
      }
      if (delta.signum() == 0) {
        return;
      }
      byte[] addressKey = assetAddressKey(asset, address);
      ByteKey key = new ByteKey(addressKey);
      holders.compute(
          key,
          (ignored, existing) -> {
            BigInteger next = existing == null ? delta : existing.delta().add(delta);
            return next.signum() == 0 ? null : new HolderDelta(asset, addressKey, next);
          });
    }

    private void flush(BatchContext ctx) throws RocksDBException {
      flushSupply(ctx);
      flushHolders(ctx);
    }

    private void flushSupply(BatchContext ctx) throws RocksDBException {
      for (Map.Entry<AssetId, BigInteger> entry : supply.entrySet()) {
        byte[] key = assetKey(entry.getKey());
        byte[] beforeBytes = ctx.get(Cf.ASSET_SUPPLY, key);
        BigInteger before = beforeBytes == null ? BigInteger.ZERO : new BigInteger(beforeBytes);
        BigInteger after = before.add(entry.getValue());
        // A never-seen asset (absent in ASSET_SUPPLY) reaching positive supply is a new first-mint,
        // i.e. a new NEWEST leaderboard entry. (A re-mint of a fully-burned asset has beforeBytes
        // != null.) Drives the NEWEST-only cache invalidation in apply() (Step 2).
        if (beforeBytes == null && after.signum() > 0) {
          newFirstMint = true;
        }
        ctx.put(Cf.ASSET_SUPPLY, key, after.toByteArray());
      }
    }

    private void flushHolders(BatchContext ctx) throws RocksDBException {
      Map<AssetId, Long> holderCounts = new HashMap<>();
      for (HolderDelta delta : holders.values()) {
        byte[] beforeBytes = ctx.get(Cf.ASSET_ADDRESS_QTY, delta.addressKey());
        BigInteger before = beforeBytes == null ? BigInteger.ZERO : new BigInteger(beforeBytes);
        BigInteger after = before.add(delta.delta());
        if (after.signum() < 0) {
          throw new IllegalStateException("negative holder quantity for " + delta.asset());
        }
        if (after.signum() == 0) {
          ctx.delete(Cf.ASSET_ADDRESS_QTY, delta.addressKey());
        } else {
          ctx.put(Cf.ASSET_ADDRESS_QTY, delta.addressKey(), after.toByteArray());
        }
        if (before.signum() <= 0 && after.signum() > 0) {
          holderCounts.merge(delta.asset(), 1L, Long::sum);
        } else if (before.signum() > 0 && after.signum() <= 0) {
          holderCounts.merge(delta.asset(), -1L, Long::sum);
        }
      }
      if (!holderCounts.isEmpty()) {
        holderCountChanged = true; // some asset's holder count moved -> MOST_HOLDERS changed
      }
      for (Map.Entry<AssetId, Long> entry : holderCounts.entrySet()) {
        applyHolderCount(ctx, entry.getKey(), entry.getValue());
      }
    }

    private void applyHolderCount(BatchContext ctx, AssetId asset, long delta)
        throws RocksDBException {
      byte[] key = assetKey(asset);
      byte[] beforeBytes = ctx.get(Cf.ASSET_HOLDER_COUNT, key);
      long before = beforeBytes == null ? 0L : readLong(beforeBytes, 0);
      long after = before + delta;
      if (after < 0) {
        throw new IllegalStateException("negative holder count for " + asset);
      }
      if (after == 0) {
        ctx.delete(Cf.ASSET_HOLDER_COUNT, key);
      } else {
        ctx.put(Cf.ASSET_HOLDER_COUNT, key, longBytes(after));
      }
    }
  }

  private record HolderDelta(AssetId asset, byte[] addressKey, BigInteger delta) {
    private HolderDelta {
      addressKey = addressKey.clone();
    }

    @Override
    public byte[] addressKey() {
      return addressKey.clone();
    }
  }

  private record UndoOp(Cf cf, byte[] key, byte[] previousValue) {
    private UndoOp {
      key = key.clone();
      previousValue = previousValue == null ? null : previousValue.clone();
    }

    @Override
    public byte[] key() {
      return key.clone();
    }

    @Override
    public byte[] previousValue() {
      return previousValue == null ? null : previousValue.clone();
    }
  }

  private record BlockUndo(IndexPoint previousTip, List<UndoOp> ops) {
    private BlockUndo(IndexPoint previousTip) {
      this(previousTip, new ArrayList<>());
    }

    private void add(UndoOp op) {
      ops.add(op);
    }
  }

  private record RollbackOrderState(long head, long next, int count) {}
}
