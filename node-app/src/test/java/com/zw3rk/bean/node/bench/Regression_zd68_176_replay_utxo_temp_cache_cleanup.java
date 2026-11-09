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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD68 / ZD176: the replay benchmark's auto-created UTxO cache directory was never deleted, on the
 * success path or when a pass threw. (+) a caller's {@code --utxo-cache} is left alone. (-) the
 * auto-created directory is gone after the body returns and after it throws.
 */
final class Regression_zd68_176_replay_utxo_temp_cache_cleanup {

  @Test
  void anAutoCreatedCacheIsDeletedAfterSuccess() throws IOException {
    Path[] seen = new Path[1];
    String result =
        ReplayBenchmarkMain.withUtxoDir(
            null,
            dir -> {
              seen[0] = dir;
              Files.writeString(dir.resolve("utxo.idx"), "x");
              return "ok";
            });
    assertEquals("ok", result);
    assertFalse(Files.exists(seen[0]), "the temp UTxO cache must not outlive the run");
  }

  @Test
  void anAutoCreatedCacheIsDeletedWhenAPassThrows() {
    Path[] seen = new Path[1];
    assertThrows(
        IllegalStateException.class,
        () ->
            ReplayBenchmarkMain.withUtxoDir(
                null,
                dir -> {
                  seen[0] = dir;
                  Files.writeString(dir.resolve("utxo.idx"), "x");
                  throw new IllegalStateException("a replay pass failed");
                }));
    assertFalse(Files.exists(seen[0]), "the temp UTxO cache must not outlive a failed run");
  }

  @Test
  void aCallersCacheIsKept(@TempDir Path cache) throws IOException {
    ReplayBenchmarkMain.withUtxoDir(
        cache,
        dir -> {
          Files.writeString(dir.resolve("utxo.idx"), "x");
          return null;
        });
    assertTrue(Files.exists(cache.resolve("utxo.idx")));
  }
}
