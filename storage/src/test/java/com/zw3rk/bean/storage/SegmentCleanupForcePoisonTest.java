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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.channels.FileChannel;
import java.nio.channels.NonWritableChannelException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class SegmentCleanupForcePoisonTest {
  @Test
  void failedCleanupForcePermanentlyPoisonsSegment(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("segment.dat");
    try (Segment segment = new Segment(0, file)) {
      segment.append(0, 0, new byte[32], new byte[] {1}, new byte[] {2});
      long originalLength = Files.size(file);
      AtomicReference<AutoCloseable> cleanupHook = new AtomicReference<>();
      try (AutoCloseable writeHook =
          RollbackUtxoStoreSupport.runAtForTest(
              RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_APPEND_WRITE_FAILURE,
              () -> {
                cleanupHook.set(
                    RollbackUtxoStoreSupport.runAtForTest(
                        RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_FSYNC,
                        () -> {
                          throw new StorageException("cleanup fsync failed");
                        }));
                throw new StorageException("append write failed");
              })) {
        try {
          StorageException failure =
              assertThrows(
                  StorageException.class,
                  () -> segment.append(1, 1, new byte[32], new byte[] {3}, new byte[] {4}, false));
          assertEquals(1, failure.getSuppressed().length);
          assertEquals("cleanup fsync failed", failure.getSuppressed()[0].getMessage());
        } finally {
          if (cleanupHook.get() != null) {
            cleanupHook.get().close();
          }
        }
      }
      assertTrue(segment.durabilityFailed());
      assertEquals(originalLength, Files.size(file), "the incomplete record was truncated");
      assertEquals(1, segment.count(), "the failed record was never published");
      assertThrows(StorageException.class, segment::sync);
      assertThrows(
          StorageException.class,
          () -> segment.append(1, 1, new byte[32], new byte[] {3}, new byte[] {4}, false));
      assertThrows(
          StorageException.class,
          () -> segment.append(1, 1, new byte[32], new byte[] {3}, new byte[] {4}));
    }
  }

  @Test
  void failedCleanupTruncatePermanentlyPoisonsSegment(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("segment.dat");
    try (Segment segment = new Segment(0, file)) {
      segment.append(0, 0, new byte[32], new byte[] {1}, new byte[] {2});
      long originalLength = Files.size(file);
      Field channelField = Segment.class.getDeclaredField("channel");
      channelField.setAccessible(true);
      FileChannel writableChannel = (FileChannel) channelField.get(segment);
      try (FileChannel readOnlyChannel = FileChannel.open(file, StandardOpenOption.READ);
          AutoCloseable writeHook =
              RollbackUtxoStoreSupport.runAtForTest(
                  RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_APPEND_WRITE_FAILURE,
                  () -> {
                    try {
                      // The partial write has landed. Make the real cleanup truncate fail.
                      channelField.set(segment, readOnlyChannel);
                    } catch (IllegalAccessException e) {
                      throw new AssertionError(e);
                    }
                    throw new StorageException("append write failed");
                  })) {
        try {
          StorageException failure =
              assertThrows(
                  StorageException.class,
                  () -> segment.append(1, 1, new byte[32], new byte[] {3}, new byte[] {4}, false));
          assertEquals(1, failure.getSuppressed().length);
          assertTrue(failure.getSuppressed()[0] instanceof NonWritableChannelException);
        } finally {
          // Restore a usable channel to prove rejection comes from the permanent latch.
          channelField.set(segment, writableChannel);
        }
      }
      assertTrue(segment.durabilityFailed());
      assertTrue(Files.size(file) > originalLength, "the failed truncate left a partial record");
      assertEquals(1, segment.count(), "the failed record was never published");
      assertThrows(StorageException.class, segment::sync);
      assertThrows(
          StorageException.class,
          () -> segment.append(1, 1, new byte[32], new byte[] {3}, new byte[] {4}, false));
      assertThrows(
          StorageException.class,
          () -> segment.append(1, 1, new byte[32], new byte[] {3}, new byte[] {4}));
    }
  }
}
