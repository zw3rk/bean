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
package com.zw3rk.bean.index.backend;

import com.zw3rk.bean.index.RocksDbIndex;
import java.nio.file.Path;
import java.util.Map;

/** Factory for the production-supported RocksDB backend. */
public final class RocksDbBackendFactory implements BackendFactory {

  @Override
  public String name() {
    return "rocksdb";
  }

  @Override
  public IndexBackend open(Map<String, String> opts) throws Exception {
    RocksDbIndex index = RocksDbIndex.open(rocksDbDir(opts), tuning(opts));
    return new SimpleIndexBackend(
        index, null, BackendCapabilities.rocksdb(), index.tip(), ProjectionSeed.EMPTY, index);
  }

  private static Path rocksDbDir(Map<String, String> opts) {
    String dir = opts.get("--rocksdb-dir");
    if (dir == null) {
      throw new IllegalArgumentException("--backend=rocksdb requires --rocksdb-dir=<dir>");
    }
    return Path.of(dir);
  }

  private static RocksDbIndex.Tuning tuning(Map<String, String> opts) {
    String blockCacheMb = opts.get("--rocksdb-block-cache-mb");
    return blockCacheMb == null || blockCacheMb.isBlank()
        ? RocksDbIndex.Tuning.defaults()
        : RocksDbIndex.Tuning.blockCacheMb(Long.parseLong(blockCacheMb));
  }
}
