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
package com.zw3rk.bean.node.relay;

import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The default in-RAM body store: a bounded, hash-keyed cache with <b>insertion-order</b> eviction
 * (not access-order) so its eldest is always the oldest-inserted block — the same block the header
 * window evicts first, so a serving thread's {@link #get} can never make {@code removeEldestEntry}
 * drop a body whose header is still in the window. Diffusion also wants the newest bodies (the
 * tip), which insertion-order keeps. Keeps the relay disk-free; for mainnet / memory-constrained
 * hosts use {@link DiskBodyStore} instead.
 *
 * <p>Not internally synchronized — the {@link WindowedChainReader} only ever calls it while holding
 * its own monitor.
 */
final class InMemoryBodyStore implements BodyStore {

  private static final HexFormat HEX = HexFormat.of();

  private final int maxBodies;
  private final LinkedHashMap<String, byte[]> cache;

  InMemoryBodyStore(int maxBodies) {
    if (maxBodies < 1) {
      throw new IllegalArgumentException("maxBodies must be >= 1");
    }
    this.maxBodies = maxBodies;
    this.cache =
        new LinkedHashMap<>(16, 0.75f, false) {
          @Override
          protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > InMemoryBodyStore.this.maxBodies;
          }
        };
  }

  @Override
  public void put(byte[] hash, byte[] body) {
    cache.put(HEX.formatHex(hash), body.clone()); // own the bytes; the caller may reuse its array
  }

  @Override
  public Optional<byte[]> get(byte[] hash) {
    // Returns the stored array (the serve path wraps it via CBOR without mutating) — no copy.
    return Optional.ofNullable(cache.get(HEX.formatHex(hash)));
  }

  @Override
  public void remove(byte[] hash) {
    cache.remove(HEX.formatHex(hash));
  }

  @Override
  public void clear() {
    cache.clear();
  }

  /** Bodies currently cached (for observability/tests). */
  int size() {
    return cache.size();
  }
}
