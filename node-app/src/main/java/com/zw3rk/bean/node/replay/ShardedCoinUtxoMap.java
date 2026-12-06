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
package com.zw3rk.bean.node.replay;

/**
 * The UTxO coin map ({@code (txId, index) -> coin}) split into {@value #SHARDS} independent {@link
 * CoinUtxoMap} shards, routed by the first tx-id byte — the genesis-sync store's
 * Maximum-Parallelism lever (M8-net #29). The serial UTxO fold (consume inputs, produce outputs)
 * was the last single-core bottleneck once decode/verify/hash/conservation were parallel; sharding
 * lets it run across cores.
 *
 * <p><b>Why txId-keyed sharding is correct for a parallel fold.</b> An output {@code (M.txId, j)}
 * and <em>every</em> input that spends it (which references {@code M.txId}) hash to the <b>same
 * shard</b> (the shard is a function of the key's tx-id only). So all spend-dependencies are
 * confined within one shard. If each shard is driven by a single thread that applies <em>its</em>
 * keys' operations in global chain order, the result is bit-identical to the serial fold: within a
 * shard a produce precedes the consume that spends it, and across shards the operations are
 * independent (disjoint keys). The tx-id is a Blake2b-256 hash, so its first byte is uniform —
 * giving an even shard split.
 *
 * <p><b>Thread-safety contract.</b> Each {@link CoinUtxoMap} shard is itself single-threaded; the
 * parallel fold must assign <b>one thread per shard</b> and have that thread touch only keys whose
 * {@link #shardOf} equals its shard. Then no two threads ever touch the same shard. {@link #put} /
 * {@link #remove} route by key and are safe to call concurrently <em>only</em> under that contract
 * (distinct shards). Outside the fold (seeding, Byron/serial paths) they are used single-threaded,
 * exactly like {@link CoinUtxoMap}.
 */
public final class ShardedCoinUtxoMap {

  /** Power-of-two shard count; the first tx-id byte masks to a shard. */
  public static final int SHARDS = 16;

  private static final int SHARD_MASK = SHARDS - 1;

  /** Returned by {@link #remove} when the key is absent. */
  public static final long NOT_FOUND = CoinUtxoMap.NOT_FOUND;

  private final CoinUtxoMap[] shards = new CoinUtxoMap[SHARDS];

  /**
   * @param expectedEntries total expected entries across all shards (split evenly).
   */
  public ShardedCoinUtxoMap(int expectedEntries) {
    this(expectedEntries, false);
  }

  /**
   * @param expectedEntries total expected entries across all shards (split evenly).
   * @param keepCredentials whether every shard also keeps each output's payment credential ({@link
   *     CoinUtxoMap#CoinUtxoMap(int, boolean)}): 80 bytes a slot instead of 48.
   */
  public ShardedCoinUtxoMap(int expectedEntries, boolean keepCredentials) {
    int perShard = Math.max(1, expectedEntries / SHARDS);
    for (int i = 0; i < SHARDS; i++) {
      shards[i] = new CoinUtxoMap(perShard, keepCredentials);
    }
  }

  /** Whether the shards keep each output's payment credential. */
  public boolean keepsCredentials() {
    return shards[0].keepsCredentials();
  }

  /**
   * The shard a key belongs to (the uniform first tx-id byte).
   *
   * @throws IllegalArgumentException if {@code txId} is not 32 bytes ({@link
   *     CoinUtxoMap#requireTxId})
   */
  public static int shardOf(byte[] txId) {
    CoinUtxoMap.requireTxId(txId);
    return txId[0] & SHARD_MASK;
  }

  /** The {@code i}-th shard — for a parallel fold that drives one thread per shard. */
  public CoinUtxoMap shard(int i) {
    return shards[i];
  }

  /** Insert or update {@code (txId, index) -> coin} (routes to the key's shard). */
  public void put(byte[] txId, long index, long coin) {
    shards[shardOf(txId)].put(txId, index, coin);
  }

  /** As {@link #put(byte[], long, long)}, with the output's payment credential (routes by key). */
  public void put(byte[] txId, long index, long coin, byte[] credential) {
    shards[shardOf(txId)].put(txId, index, coin, credential);
  }

  /**
   * As {@link #remove(byte[], long)}, also copying the removed output's payment credential into
   * {@code credentialOut} at {@code offset} ({@link CoinUtxoMap#remove(byte[], long, byte[],
   * int)}).
   */
  public long remove(byte[] txId, long index, byte[] credentialOut, int offset) {
    return shards[shardOf(txId)].remove(txId, index, credentialOut, offset);
  }

  /** Whether {@code (txId, index)} is present, without removing it (routes by key). */
  public boolean contains(byte[] txId, long index) {
    return shards[shardOf(txId)].contains(txId, index);
  }

  /** Remove {@code (txId, index)} and return its coin, or {@link #NOT_FOUND} (routes by key). */
  public long remove(byte[] txId, long index) {
    return shards[shardOf(txId)].remove(txId, index);
  }

  /** Total live entries across all shards. */
  public int size() {
    int n = 0;
    for (CoinUtxoMap s : shards) {
      n += s.size();
    }
    return n;
  }
}
