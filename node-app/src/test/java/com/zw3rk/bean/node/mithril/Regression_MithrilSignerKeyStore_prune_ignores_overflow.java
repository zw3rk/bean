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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NOD30-3 (1): {@link MithrilSignerKeyStore#pruneBelow} must skip a stray over-long digit filename
 * (20+ digits overflow {@code long}) instead of aborting retention pruning for every other key.
 */
final class Regression_MithrilSignerKeyStore_prune_ignores_overflow {

  @Test
  void strayOverflowFilenameDoesNotAbortPruning(@TempDir Path dir) throws Exception {
    byte[] key = new byte[32];
    Files.write(dir.resolve("bls-epoch-5.key"), key);
    Files.write(dir.resolve("bls-epoch-50.key"), key);
    Path stray = dir.resolve("bls-epoch-1234567890123456789012345.key");
    Files.write(stray, key);
    Path unrelated = dir.resolve("notes.txt");
    Files.write(unrelated, new byte[] {0x1});

    MithrilSignerKeyStore store = new MithrilSignerKeyStore(dir);
    assertDoesNotThrow(
        () -> store.pruneBelow(10), "an unparseable epoch filename must not abort pruning");

    assertFalse(Files.exists(dir.resolve("bls-epoch-5.key")), "older valid epoch key is pruned");
    assertTrue(Files.exists(dir.resolve("bls-epoch-50.key")), "newer valid epoch key is kept");
    assertTrue(Files.exists(stray), "the stray file is left alone, not deleted");
    assertTrue(Files.exists(unrelated), "non-key files are untouched");
  }
}
