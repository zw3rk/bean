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
package com.zw3rk.bean.storage.api;

import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/**
 * Narrow neutral-byte writer for creating a new settled block store.
 *
 * <p>The facade exposes no provider layout, segment, or engine type. It only creates an absent
 * store, appends consecutive block tuples, optionally syncs a batch, and closes it.
 */
public final class SettledBlockWriter implements AutoCloseable {

  private ImmutableDb store;
  private long previousSlot = -1L;
  private boolean previousSlotWasRepeat = false;

  private SettledBlockWriter(ImmutableDb store) {
    this.store = Objects.requireNonNull(store, "store");
  }

  /** Create a new settled store at an absent path. Existing paths are never opened for mutation. */
  public static SettledBlockWriter create(Path root) {
    Objects.requireNonNull(root, "root");
    if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("settled store path already exists: " + root);
    }
    return new SettledBlockWriter(new ImmutableDb(root));
  }

  /**
   * Append one consecutive block, copying every caller-owned byte array at the boundary. Slots must
   * be non-decreasing with at most one consecutive repeat (a repeated slot is the epoch boundary
   * re-announce shape); anything else is rejected before touching the store.
   */
  public synchronized void append(
      long blockNumber, long slot, byte[] hash, byte[] headerCbor, byte[] bodyCbor) {
    if (slot < 0) {
      throw new IllegalArgumentException("settled block slot is negative: " + slot);
    }
    if (slot < previousSlot) {
      throw new IllegalArgumentException(
          "settled block slots must not decrease: " + slot + " after " + previousSlot);
    }
    if (slot == previousSlot && previousSlotWasRepeat) {
      throw new IllegalArgumentException("settled block slot repeats twice in a row: " + slot);
    }
    requireOpen()
        .append(
            blockNumber,
            slot,
            SettledBlockReader.fixedBytes(hash, 32, "hash"),
            SettledBlockReader.copyBytes(headerCbor, "headerCbor"),
            SettledBlockReader.copyBytes(bodyCbor, "bodyCbor"));
    previousSlotWasRepeat = slot == previousSlot;
    previousSlot = slot;
  }

  /** Force a previously appended batch to durable storage. */
  public synchronized void sync() {
    requireOpen().sync();
  }

  @Override
  public synchronized void close() {
    if (store != null) {
      store.close();
      store = null;
    }
  }

  private ImmutableDb requireOpen() {
    if (store == null) {
      throw new IllegalStateException("settled block writer is closed");
    }
    return store;
  }
}
