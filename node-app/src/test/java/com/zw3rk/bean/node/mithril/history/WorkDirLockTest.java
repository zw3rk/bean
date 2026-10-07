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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The single-writer lock the backfill and the decode scan share on their work directory. */
class WorkDirLockTest {

  @TempDir Path dir;

  @Test
  void aSecondHolderOfTheSameDirectoryIsRefused() throws Exception {
    try (WorkDirLock first = WorkDirLock.acquire(dir)) {
      IOException refused = assertThrows(IOException.class, () -> WorkDirLock.acquire(dir));
      assertTrue(refused.getMessage().contains("in use"), refused.getMessage());
    }
  }

  /** The OS lock itself, not only the in-JVM guard: a second channel on the file cannot lock it. */
  @Test
  void theHolderTakesAnOsFileLockOnTheLockFile() throws Exception {
    try (WorkDirLock first = WorkDirLock.acquire(dir);
        java.nio.channels.FileChannel other =
            java.nio.channels.FileChannel.open(
                dir.toRealPath().resolve(WorkDirLock.LOCK_FILE_NAME),
                java.nio.file.StandardOpenOption.WRITE)) {
      assertThrows(java.nio.channels.OverlappingFileLockException.class, other::tryLock);
    }
  }

  @Test
  void theLockIsFreeAgainAfterClose() throws Exception {
    WorkDirLock.acquire(dir).close();
    assertDoesNotThrow(() -> WorkDirLock.acquire(dir).close());
  }

  @Test
  void differentDirectoriesDoNotBlockEachOther() throws Exception {
    try (WorkDirLock a = WorkDirLock.acquire(dir.resolve("a"));
        WorkDirLock b = WorkDirLock.acquire(dir.resolve("b"))) {
      assertTrue(true);
    }
  }

  @Test
  void theBackfillCliRefusesAWorkDirectoryThatIsInUse() throws Exception {
    try (WorkDirLock held = WorkDirLock.acquire(dir)) {
      String[] args = {
        "--to-chunk",
        "0",
        "--work-dir",
        dir.toString(),
        "--digests-file",
        dir.resolve("none").toString()
      };
      IOException refused =
          assertThrows(IOException.class, () -> MithrilHistoryBackfillMain.run(args, null));
      assertTrue(refused.getMessage().contains("in use"), refused.getMessage());
    }
  }
}
