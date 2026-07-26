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
package com.zw3rk.bean.node.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Bitgongjakso-owned structural contract for node-ops consumers of the bounded N2N seams. */
final class NodeOpsSplitBoundaryTest {

  @Test
  void conditionalOperatorMainsUseOnlyTheNeutralN2nSurface() throws IOException {
    Path module = moduleRoot(Path.of("").toAbsolutePath().normalize());
    for (String relative :
        List.of(
            "src/main/java/com/zw3rk/bean/node/FollowStallProbeMain.java",
            "src/main/java/com/zw3rk/bean/node/leios/BlockCaptureMain.java",
            "src/main/java/com/zw3rk/bean/node/sync/PeerDiscoveryMain.java")) {
      String source = Files.readString(module.resolve(relative));
      assertFalse(source.contains("MultiPeerFollower"), relative);
      assertFalse(source.contains("FromGenesisSync"), relative);
      assertFalse(source.contains("com.zw3rk.bean.node.ChainSyncPipeline"), relative);
    }
  }

  @Test
  void locatesTheModuleFromAnIsolatedBitgongOwnerRoot(@TempDir Path ownerRoot) throws IOException {
    Path module = Files.createDirectory(ownerRoot.resolve("node-ops-tools"));
    Files.writeString(module.resolve("build.gradle.kts"), "plugins { application }\n");

    assertEquals(module, moduleRoot(module));
  }

  private static Path moduleRoot(Path cwd) {
    if (Files.isDirectory(cwd.resolve("node-ops-tools"))) {
      return cwd.resolve("node-ops-tools");
    }
    if (cwd.getFileName() != null
        && cwd.getFileName().toString().equals("node-ops-tools")
        && Files.isDirectory(cwd.resolveSibling("node-diffusion"))) {
      return cwd;
    }
    throw new IllegalStateException("cannot locate node-ops-tools module from " + cwd);
  }
}
