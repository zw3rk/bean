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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import org.junit.jupiter.api.Test;

/**
 * CN158 — a storage-owned disk fault is thrown as a {@link StorageException} so {@link
 * StorageFailures} classifies it (upstream {@code FsError -> ShutdownNode}); the classifier itself
 * stays narrow. The settled-flush site is pinned in {@code LedgerHandleFoldObserverTest}.
 */
final class Regression_cn158_settled_flush_fault_is_a_storage_failure {

  @Test
  void aWrappedDiskFaultIsClassified() { // +
    assertTrue(
        StorageFailures.isStorageFailure(
            new StorageException("folding settled UTxO layers failed", new IOException("EIO"))));
    assertTrue(
        StorageFailures.isStorageFailure(
            new RuntimeException(new StorageException("forcing directory", new IOException()))));
  }

  @Test
  void aPlainUncheckedIoExceptionIsStillNotClassified() { // -  (HTTP / key files stay unclassified)
    assertFalse(StorageFailures.isStorageFailure(new UncheckedIOException(new IOException("http"))));
  }
}
