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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;

/**
 * A bounded in-memory {@link BlockStore} retaining a recent window of whole blocks for a standalone
 * deployment (ADR-0011) — fed by the ingest driver as blocks roll forward, evicting the oldest past
 * {@code maxBlocks} so heap stays bounded. {@link #rollbackToHeight} drops blocks newer than a
 * rolled-back tip (reorg). Thread-safe (ingest writes, the servers read).
 */
public final class InMemoryBlockStore implements BlockStore {

  private static final HexFormat HEX = HexFormat.of();

  private final int maxBlocks;
  private final Map<String, byte[]> byHash = new HashMap<>();
  private final NavigableMap<Long, String> byHeight = new TreeMap<>();

  public InMemoryBlockStore(int maxBlocks) {
    if (maxBlocks < 1) {
      throw new IllegalArgumentException("maxBlocks must be >= 1");
    }
    this.maxBlocks = maxBlocks;
  }

  /** Retain a block; evicts the oldest once the window exceeds {@code maxBlocks}. */
  public synchronized void put(long blockNo, byte[] hash, byte[] block) {
    String hex = HEX.formatHex(hash);
    byHash.put(hex, block.clone());
    byHeight.put(blockNo, hex);
    while (byHeight.size() > maxBlocks) {
      byHash.remove(byHeight.pollFirstEntry().getValue());
    }
    notifyAll(); // wake any chain-sync firehose awaiting a new block (awaitBlockByHeight)
  }

  @Override
  public synchronized OptionalLong lowestHeight() {
    return byHeight.isEmpty() ? OptionalLong.empty() : OptionalLong.of(byHeight.firstKey());
  }

  @Override
  public synchronized OptionalLong heightByHash(byte[] hash) {
    String hex = HEX.formatHex(hash);
    for (Map.Entry<Long, String> e : byHeight.entrySet()) {
      if (e.getValue().equals(hex)) {
        return OptionalLong.of(e.getKey());
      }
    }
    return OptionalLong.empty();
  }

  @Override
  public synchronized Optional<byte[]> awaitBlockByHeight(long blockNo, long timeoutMillis) {
    long deadline = System.currentTimeMillis() + timeoutMillis;
    while (true) {
      String hex = byHeight.get(blockNo);
      if (hex != null) {
        return copy(byHash.get(hex));
      }
      long remaining = deadline - System.currentTimeMillis();
      if (remaining <= 0) {
        return Optional.empty(); // timed out — the firehose loops and asks again
      }
      try {
        wait(remaining);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        return Optional.empty();
      }
    }
  }

  /** Drop every retained block with height &gt; {@code keepThroughBlockNo} (reorg rollback). */
  public synchronized void rollbackToHeight(long keepThroughBlockNo) {
    NavigableMap<Long, String> newer = byHeight.tailMap(keepThroughBlockNo, false);
    for (String hex : new ArrayList<>(newer.values())) {
      byHash.remove(hex);
    }
    newer.clear();
  }

  /** Drop live-tip blocks newer than {@code target}, or clear all if the target is not retained. */
  public synchronized void rollbackToPoint(IndexPoint target) {
    Objects.requireNonNull(target, "target");
    OptionalLong height = heightByHash(target.hash());
    rollbackToHeight(height.orElse(-1));
  }

  /** Drop every retained live-tip block. */
  public synchronized void rollbackToOrigin() {
    rollbackToHeight(-1);
  }

  @Override
  public synchronized Optional<byte[]> blockByHash(byte[] hash) {
    return copy(byHash.get(HEX.formatHex(hash)));
  }

  @Override
  public synchronized Optional<byte[]> blockByHeight(long blockNo) {
    String hex = byHeight.get(blockNo);
    return hex == null ? Optional.empty() : copy(byHash.get(hex));
  }

  @Override
  public synchronized Optional<byte[]> tipBlock() {
    return byHeight.isEmpty()
        ? Optional.empty()
        : copy(byHash.get(byHeight.lastEntry().getValue()));
  }

  public synchronized int size() {
    return byHeight.size();
  }

  private static Optional<byte[]> copy(byte[] b) {
    return b == null ? Optional.empty() : Optional.of(b.clone());
  }
}
