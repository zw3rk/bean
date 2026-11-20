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
package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Mithril boot stall (2026-11-18). The production store is opened through the seven-argument
 * constructor (FullNodeMain.openChainDb) with the verified snapshot AnnTip as its parent. With the
 * default posture (exact chain-extension enforcement OFF) that constructor drops the parent, so an
 * empty store cannot position the snapshot point, and MultiPeerFollower.openFragment refuses every
 * peer at the M3 hash-only-anchor gate. A fresh Mithril boot in multi-peer mode never adopts.
 */
class Regression_mithril_boot_stall_snapshot_point_positioned_on_default_posture {

  @Test
  void anEmptyStorePositionsTheVerifiedSnapshotPointWithEnforcementOff(@TempDir Path dir)
      throws Exception {
    byte[] snapshotHash = new byte[32];
    Arrays.fill(snapshotHash, (byte) 0x7f);
    ChainExtension.Parent snapshotTip =
        new ChainExtension.Parent(4_866_829L, 128_286_699L, snapshotHash);
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            432,
            dir.resolve("volatile-fragment"),
            (block, parent) -> true,
            snapshotTip,
            false, // the shipped default: -Dcardano.bean.chain-extension.enforce is OFF
            null)) {
      Optional<ChainExtension.Parent> parent = db.extensionParent(snapshotHash);
      assertTrue(
          parent.isPresent() && parent.get().positioned(),
          "the verified snapshot tip must position the first fragment anchor on an empty store");
    }
  }
}
