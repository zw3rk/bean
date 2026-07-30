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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.backfill.BackfillJob;
import com.zw3rk.bean.index.dex.WingRidersV2ImmutableDbProbeMain;
import com.zw3rk.bean.index.ingest.BlockVersionBackfill;
import com.zw3rk.bean.index.ingest.ImmutableDbBackfill;
import com.zw3rk.bean.index.ingest.MultiEraBlockDecoder;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SettledBlockBoundaryTest {

  private static final String RAW_STORAGE_TYPE = "com/zw3rk/bean/storage/ImmutableDb";
  private static final String RAW_STORED_BLOCK_TYPE = "com/zw3rk/bean/storage/StoredBlock";
  private static final String SETTLED_READER_TYPE =
      "com/zw3rk/bean/storage/api/SettledBlockReader";

  @TempDir Path temporaryDirectory;

  @Test
  void staticSettledBlockConsumersUseOnlyTheOwnerSafeReader() throws IOException {
    List<Class<?>> consumers =
        List.of(
            AccountingBootstrapCatchup.class,
            BeanIndexMain.class,
            Cip25BackfillMain.class,
            CntDexExportMain.class,
            ImmutableDbBlockStore.class,
            OracleSoakMain.class,
            RocksDbProjectionRepair.class,
            BackfillJob.class,
            WingRidersV2ImmutableDbProbeMain.class,
            BlockVersionBackfill.class,
            ImmutableDbBackfill.class,
            MultiEraBlockDecoder.class);

    for (Class<?> consumer : consumers) {
      assertOwnerSafe(consumer, true);
      assertNestedOwnerSafe(consumer);
    }
  }

  @Test
  void beanIndexRuntimeClosesItsReaderWhenStartupFails() {
    Path root = temporaryDirectory.resolve("startup-failure");
    try (ImmutableDb ignored = new ImmutableDb(root)) {
      // establish a valid settled store
    }
    AtomicReference<SettledBlockReader> opened = new AtomicReference<>();
    IllegalStateException startupFailure = new IllegalStateException("synthetic startup failure");

    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class,
            () ->
                BeanIndexMain.withSettledReader(
                    root.toString(),
                    reader -> {
                      opened.set(reader);
                      throw startupFailure;
                    }));

    assertSame(startupFailure, thrown);
    assertThrows(SettledBlockReader.ClosedStoreException.class, opened.get()::size);
  }

  private static void assertNestedOwnerSafe(Class<?> enclosing) throws IOException {
    for (Class<?> nested : enclosing.getDeclaredClasses()) {
      assertOwnerSafe(nested, false);
      assertNestedOwnerSafe(nested);
    }
  }

  private static void assertOwnerSafe(Class<?> type, boolean requireReader) throws IOException {
    String classFile = "/" + type.getName().replace('.', '/') + ".class";
    String bytecode;
    try (InputStream input = type.getResourceAsStream(classFile)) {
      assertTrue(input != null, () -> "missing class bytes for " + type.getName());
      bytecode = new String(input.readAllBytes(), StandardCharsets.ISO_8859_1);
    }
    assertFalse(
        bytecode.contains(RAW_STORAGE_TYPE),
        () -> type.getName() + " still depends on the raw settled-store engine");
    assertFalse(
        bytecode.contains(RAW_STORED_BLOCK_TYPE),
        () -> type.getName() + " still depends on the raw settled-block value");
    if (requireReader) {
      assertTrue(
          bytecode.contains(SETTLED_READER_TYPE),
          () -> type.getName() + " does not depend on the owner-safe settled-block reader");
    }
  }
}
