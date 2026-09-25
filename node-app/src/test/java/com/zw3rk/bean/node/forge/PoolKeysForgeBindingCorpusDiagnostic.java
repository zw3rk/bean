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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.crypto.Blake2b;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * C-KESOC corpus diagnostic: run {@link PoolKeys#loadForForging} over every real pool key dir under
 * a local root, and print one verdict line per dir. It proves the producer-boot check against real
 * cardano-cli key sets, which are secrets and are never committed.
 *
 * <p>Self-skips unless {@code BEAN_POOLKEYS_CORPUS} names a directory. A key dir is any directory
 * holding {@code kes.skey}, {@code vrf.skey} and {@code opcert.cert}. Only the pool id and the
 * verdict are printed; no key material.
 *
 * <pre>
 *   BEAN_POOLKEYS_CORPUS=$HOME/pool-keys nix develop -c gradle :node-app:test \
 *     --tests '*PoolKeysForgeBindingCorpusDiagnostic'
 * </pre>
 */
final class PoolKeysForgeBindingCorpusDiagnostic {

  @Test
  void everyKeyDirUnderTheCorpusRoot() throws IOException {
    String root = System.getenv("BEAN_POOLKEYS_CORPUS");
    Assumptions.assumeTrue(
        root != null && Files.isDirectory(Path.of(root)),
        "set BEAN_POOLKEYS_CORPUS=<dir> to check real pool key sets");
    List<Path> dirs;
    try (Stream<Path> walk = Files.walk(Path.of(root))) {
      dirs =
          walk.filter(p -> Files.isRegularFile(p.resolve("kes.skey")))
              .filter(p -> Files.isRegularFile(p.resolve("vrf.skey")))
              .filter(p -> Files.isRegularFile(p.resolve("opcert.cert")))
              .sorted()
              .toList();
    }
    int ok = 0;
    for (Path dir : dirs) {
      try {
        PoolKeys keys = PoolKeys.loadForForging(dir);
        String poolId = HexFormat.of().formatHex(Blake2b.hash224(keys.coldVerificationKey()));
        System.out.println("C-KESOC-CORPUS OK       " + dir + " pool=" + poolId);
        ok++;
      } catch (IOException | RuntimeException e) {
        System.out.println("C-KESOC-CORPUS REFUSED  " + dir + " : " + e.getMessage());
      }
    }
    System.out.println("C-KESOC-CORPUS SUMMARY  dirs=" + dirs.size() + " ok=" + ok);
  }
}
