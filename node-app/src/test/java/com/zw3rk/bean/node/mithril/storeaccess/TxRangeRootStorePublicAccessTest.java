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
package com.zw3rk.bean.node.mithril.storeaccess;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.node.mithril.TxRangeRootStore;
import com.zw3rk.bean.node.mithril.TxRangeRootStoreFile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The canonical store is the one MW4 (package {@code ...mithril.history}) opens, so {@code open}
 * and {@code rebuild} must be callable from OUTSIDE the {@code ...mithril} package (plan section 8
 * item 3). This test deliberately lives in a different package: it does not compile while the class
 * or either factory is package-private.
 */
final class TxRangeRootStorePublicAccessTest {

  private static final int MAGIC = 764824073;

  @Test
  void openAndRebuildAreCallableFromAnotherPackageAndYieldATxRangeRootStore(@TempDir Path dir)
      throws IOException {
    try (TxRangeRootStoreFile opened = TxRangeRootStoreFile.open(dir, MAGIC)) {
      TxRangeRootStore store = opened;
      store.appendEmpty(0);
      assertEquals(15L, store.settledEnd());
    }
    Files.delete(dir.resolve("ctx-ranges.ckpt"));
    try (TxRangeRootStoreFile rebuilt = TxRangeRootStoreFile.rebuild(dir, MAGIC)) {
      TxRangeRootStore store = rebuilt;
      assertEquals(0L, store.settledEnd()); // no records: an empty window is not recoverable
    }
  }
}
