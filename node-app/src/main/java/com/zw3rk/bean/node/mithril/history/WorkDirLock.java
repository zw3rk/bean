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

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A single-writer lock on a history-tool work directory, shared by the Mithril history backfill and
 * the history decode scan: both keep a cursor and append-only files there, so two processes on one
 * directory would corrupt each other's resume state.
 *
 * <p>The lock is an OS file lock ({@link FileChannel#tryLock()}) on {@value #LOCK_FILE_NAME}, so it
 * is released by the kernel when the process dies, even on a kill. A second holder in the same JVM
 * is refused too.
 */
public final class WorkDirLock implements AutoCloseable {

  /** The lock file's name inside the work directory. */
  public static final String LOCK_FILE_NAME = "work.lock";

  /**
   * Lock files this JVM holds. A second {@link FileChannel} on a locked file would be refused by
   * {@code tryLock}, but closing it afterwards can drop the first channel's OS lock (POSIX
   * per-process lock semantics), so a same-JVM conflict is refused before any channel is opened.
   */
  private static final Set<Path> HELD = ConcurrentHashMap.newKeySet();

  private final Path file;
  private final FileChannel channel;
  private final FileLock lock;

  private WorkDirLock(Path file, FileChannel channel, FileLock lock) {
    this.file = file;
    this.channel = channel;
    this.lock = lock;
  }

  /**
   * Take the lock on {@code workDir} (created if absent).
   *
   * @throws IOException if another process or another holder in this JVM already holds it
   */
  public static WorkDirLock acquire(Path workDir) throws IOException {
    Files.createDirectories(workDir);
    Path file = workDir.toRealPath().resolve(LOCK_FILE_NAME);
    if (!HELD.add(file)) {
      throw inUse(workDir, file);
    }
    try {
      FileChannel channel =
          FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
      try {
        FileLock lock = channel.tryLock();
        if (lock == null) {
          throw inUse(workDir, file);
        }
        return new WorkDirLock(file, channel, lock);
      } catch (IOException | RuntimeException e) {
        channel.close();
        throw e;
      }
    } catch (IOException | RuntimeException e) {
      HELD.remove(file);
      throw e;
    }
  }

  private static IOException inUse(Path workDir, Path file) {
    return new IOException(
        "work directory "
            + workDir
            + " is in use by another process (lock held on "
            + file
            + "); use one work directory per running tool");
  }

  @Override
  public void close() throws IOException {
    try {
      lock.release();
    } finally {
      try {
        channel.close();
      } finally {
        HELD.remove(file);
      }
    }
  }
}
