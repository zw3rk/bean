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

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2e follow-up: the directory fsync after a rename is best effort. The rename and the DSYNC'd file
 * content are already in place, so a filesystem that cannot open or force a directory must not make
 * every append, ledger record or policy write fail.
 */
final class TxRangeRootStoreFileFsyncDirectoryTest {

  @Test
  void aDirectoryThatCannotBeOpenedIsTolerated(@TempDir Path tmp) {
    assertDoesNotThrow(() -> TxRangeRootStoreFile.fsyncDirectory(tmp.resolve("no-such-dir")));
  }

  @Test
  void anOrdinaryDirectoryIsSynced(@TempDir Path tmp) {
    assertDoesNotThrow(() -> TxRangeRootStoreFile.fsyncDirectory(tmp));
  }
}
