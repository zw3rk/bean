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

import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.SnapshotBootstrap;
import java.nio.file.Path;
import java.util.Map;

/** Builds the fast on-heap snapshot backend. */
public final class SnapshotBackendFactory implements BackendFactory {

  @Override
  public String name() {
    return "snapshot";
  }

  @Override
  public IndexBackend open(Map<String, String> opts) throws Exception {
    InMemoryIndex index = new InMemoryIndex();
    String snapshotDir = opts.get("--snapshot");
    if (snapshotDir != null) {
      SnapshotBootstrap.Result r =
          SnapshotBootstrap.run(
              index, Path.of(snapshotDir), networkId(opts.getOrDefault("--network", "preview")));
      System.out.println(
          "[bean-index] bootstrapped "
              + r.entries()
              + " UTxOs from snapshot; tip="
              + r.tip());
    }
    return new SimpleIndexBackend(
        index,
        null,
        BackendCapabilities.snapshot(),
        index.tip(),
        ProjectionSeed.EMPTY,
        null);
  }

  private static int networkId(String network) {
    return "mainnet".equalsIgnoreCase(network) ? 1 : 0;
  }
}
