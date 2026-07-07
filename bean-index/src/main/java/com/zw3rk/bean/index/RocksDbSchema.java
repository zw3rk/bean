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

import java.util.ArrayList;
import java.util.List;
import org.rocksdb.BlockBasedTableConfig;
import org.rocksdb.BloomFilter;
import org.rocksdb.Cache;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.LRUCache;
import org.rocksdb.RocksDB;

/**
 * Shared RocksDB column-family + options construction for the writer ({@link RocksDbIndex}) and the
 * read-only export view ({@link RocksDbReadView}). It pins both to the identical {@link
 * RocksDbIndex.Cf} enum order and {@link RocksDbIndex#SCHEMA_VERSION} so a {@code openAsSecondary}
 * / {@code openReadOnly} on the writer's store passes byte-identical CF descriptors (ADR-0039
 * §CF-schema pinning). The descriptor order is the single source of truth: {@code DEFAULT} first,
 * then the {@code Cf} constants in declaration order (matching {@link RocksDbIndex}'s constructor
 * loop).
 */
final class RocksDbSchema {

  /** The writer's schema version — the read view must open at the same version. */
  static final int SCHEMA_VERSION = RocksDbIndex.SCHEMA_VERSION;

  /**
   * The export read view's default block cache. Small on purpose: the CNT emit only co-scans three
   * tiny projection CFs, and on the capacity-constrained serving box the secondary must not
   * pressure the node's ~50 GB heap (PRD §2 "Memory cap"). Overridable via {@code
   * bean.index.rocksdb.blockCacheMb} / {@code BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB}.
   */
  static final long DEFAULT_READ_BLOCK_CACHE_BYTES = 256L << 20;

  private static final int BLOOM_BITS_PER_KEY = 10;
  private static final int TABLE_BLOCK_SIZE = 16 << 10;

  private RocksDbSchema() {}

  /** The ordered column-family names, {@code DEFAULT} first then every {@link RocksDbIndex.Cf}. */
  static List<byte[]> columnFamilyNames() {
    List<byte[]> names = new ArrayList<>(RocksDbIndex.Cf.values().length + 1);
    names.add(RocksDB.DEFAULT_COLUMN_FAMILY.clone());
    for (RocksDbIndex.Cf c : RocksDbIndex.Cf.values()) {
      names.add(c.bytes());
    }
    return names;
  }

  /**
   * The block-cache byte budget from config, defaulting to {@link #DEFAULT_READ_BLOCK_CACHE_BYTES}.
   */
  static long configuredReadBlockCacheBytes() {
    String configured =
        System.getProperty(
            "bean.index.rocksdb.blockCacheMb", System.getenv("BEAN_INDEX_ROCKSDB_BLOCK_CACHE_MB"));
    if (configured == null || configured.isBlank()) {
      return DEFAULT_READ_BLOCK_CACHE_BYTES;
    }
    long mb = Long.parseLong(configured.trim());
    if (mb <= 0) {
      throw new IllegalArgumentException("block cache MB must be positive");
    }
    return mb << 20;
  }

  /**
   * A read-open options bundle: the {@link DBOptions}, a shared {@link ColumnFamilyOptions} (one
   * instance backs every descriptor, exactly as {@link RocksDbIndex}'s constructor does), the block
   * cache / bloom filter / table config, and the ordered {@link ColumnFamilyDescriptor} list. The
   * caller owns it for the DB's lifetime and {@link #close()}s it <em>after</em> the {@code
   * RocksDB} handle is closed. The tuning mirrors the writer's read-relevant table config (bloom
   * filter, cached index/filter blocks) but is read-oriented: {@code createIfMissing(false)} and no
   * write buffers.
   */
  static ReadOpenOptions openReadOptions(long blockCacheBytes) {
    Cache blockCache = null;
    BloomFilter bloomFilter = null;
    BlockBasedTableConfig tableConfig;
    DBOptions dbOptions = null;
    ColumnFamilyOptions cfOptions = null;
    try {
      RocksDB.loadLibrary();
      blockCache = new LRUCache(blockCacheBytes);
      bloomFilter = new BloomFilter(BLOOM_BITS_PER_KEY, false);
      tableConfig =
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
      dbOptions = new DBOptions().setCreateIfMissing(false).setCreateMissingColumnFamilies(false);
      cfOptions =
          new ColumnFamilyOptions()
              .setTableFormatConfig(tableConfig)
              .setOptimizeFiltersForHits(true)
              .setLevelCompactionDynamicLevelBytes(true);
      List<ColumnFamilyDescriptor> descriptors = new ArrayList<>();
      for (byte[] name : columnFamilyNames()) {
        descriptors.add(new ColumnFamilyDescriptor(name, cfOptions));
      }
      return new ReadOpenOptions(dbOptions, cfOptions, blockCache, bloomFilter, descriptors);
    } catch (RuntimeException e) {
      if (cfOptions != null) {
        cfOptions.close();
      }
      if (dbOptions != null) {
        dbOptions.close();
      }
      if (bloomFilter != null) {
        bloomFilter.close();
      }
      if (blockCache != null) {
        blockCache.close();
      }
      throw e;
    }
  }

  /** Native option handles that must outlive the {@code RocksDB} handle they configured. */
  record ReadOpenOptions(
      DBOptions dbOptions,
      ColumnFamilyOptions cfOptions,
      Cache blockCache,
      BloomFilter bloomFilter,
      List<ColumnFamilyDescriptor> descriptors)
      implements AutoCloseable {

    @Override
    public void close() {
      // Close in reverse construction order; each is an independent native handle.
      cfOptions.close();
      dbOptions.close();
      bloomFilter.close();
      blockCache.close();
    }
  }
}
