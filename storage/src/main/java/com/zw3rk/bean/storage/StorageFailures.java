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

import com.zw3rk.bean.storage.api.SettledBlockReader;

/**
 * WS81 item 3 — which failures are <b>storage failures</b>: the class upstream shuts the whole node
 * down for, wherever it occurs, even on a peer's mini-protocol thread.
 *
 * <p><b>Upstream.</b> {@code consensusRethrowPolicy} ({@code ouroboros-consensus} {@code
 * release-ouroboros-consensus-4.2.0.0} {@code
 * ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/Node/RethrowPolicy.hs:55-90})
 * maps {@code DbMarkerError}, {@code DbLocked}, {@code ChainDbFailure}, the {@code
 * UnexpectedFailure} of the VolatileDB and ImmutableDB, {@code FsError} and {@code ClosedDBError}
 * to {@code ShutdownNode}: "Any exceptions in the storage layer should terminate the node" ({@code
 * :56}), and "the node /must/ be restarted (triggering recovery)" ({@code :119-120}). A misuse of
 * the storage API ({@code ApiMisuse}, {@code :69}, {@code :75}) is {@code ourBug} there, which ends
 * only the peer.
 *
 * <p><b>Here.</b> A storage failure is one of the types this module throws for a disk I/O failure,
 * corruption, or a closed store, anywhere in the cause chain:
 *
 * <ul>
 *   <li>{@link StorageException} (I/O, corruption, closed EB-tx and collateral-fee stores);
 *   <li>{@link RollbackUtxoStore.CorruptStoreException} and {@link
 *       RollbackUtxoStore.UnsafeCleanupException} (the UTxO LSM directory);
 *   <li>{@link SettledBlockReader.CorruptStoreException} and {@link
 *       SettledBlockReader.ClosedStoreException}.
 * </ul>
 *
 * <p>Not classified, because the type does not tell a storage fault from anything else: a plain
 * {@link java.io.UncheckedIOException} (also HTTP and key files), a plain {@link
 * IllegalStateException} (a closed {@code MemorySegment} arena throws the JDK's generic one), and
 * {@link InternalError} (an mmap fault, but also any JVM-internal error).
 *
 * <p>The storage module is a dependency-free leaf (ADR-0006), so it only classifies; {@code
 * FullNodeMain} registers this with {@code NodeFatal}, which routes a classified failure to the
 * node-wide halt.
 */
public final class StorageFailures {

  /** At most this many links of a cause chain are inspected (a bound, and cycle-safe). */
  private static final int MAX_CAUSES = 16;

  private StorageFailures() {}

  /** Whether {@code failure}, or any of its causes, is a storage failure (see the class doc). */
  public static boolean isStorageFailure(Throwable failure) {
    Throwable t = failure;
    for (int i = 0; t != null && i < MAX_CAUSES; i++) {
      if (t instanceof StorageException
          || t instanceof RollbackUtxoStore.CorruptStoreException
          || t instanceof RollbackUtxoStore.UnsafeCleanupException
          || t instanceof SettledBlockReader.CorruptStoreException
          || t instanceof SettledBlockReader.ClosedStoreException) {
        return true;
      }
      Throwable next = t.getCause();
      if (next == t) {
        break;
      }
      t = next;
    }
    return false;
  }
}
