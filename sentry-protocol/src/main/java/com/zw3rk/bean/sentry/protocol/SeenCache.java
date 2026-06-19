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
package com.zw3rk.bean.sentry.protocol;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A bounded "have I seen this transaction id before, from any peer?" set — the sentry's seenpool
 * (design §3.1). Shared across a sensor's peer connections so the {@code bodies-new-local} policy
 * fetches each body only once. Bounded LRU: the oldest ids age out so memory stays flat under a
 * sustained tx flood. Thread-safe (called from each connection's tx-submission thread).
 *
 * <p>This is <em>not</em> a mempool: nothing here is validated, and presence means only "observed",
 * never "accepted".
 */
public final class SeenCache {

  private final int maxSize;
  private final LinkedHashMap<String, Boolean> map;

  public SeenCache(int maxSize) {
    this.maxSize = maxSize;
    this.map =
        new LinkedHashMap<>(1024, 0.75f, false) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > SeenCache.this.maxSize;
          }
        };
  }

  /** Record {@code txId}; returns {@code true} iff it was not already present (newly seen). */
  public synchronized boolean markIfNew(byte[] txId) {
    return map.put(key(txId), Boolean.TRUE) == null;
  }

  /** Whether {@code txId} has been seen (without recording it). */
  public synchronized boolean contains(byte[] txId) {
    return map.containsKey(key(txId));
  }

  public synchronized int size() {
    return map.size();
  }

  private static String key(byte[] txId) {
    return HexFormat.of().formatHex(txId);
  }
}
