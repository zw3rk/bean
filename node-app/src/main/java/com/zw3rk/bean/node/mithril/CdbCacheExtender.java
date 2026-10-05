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

import com.zw3rk.bean.node.mithril.IncrementalTrioDigester.GateState;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.ClosedChannelException;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * Keeps the {@link ImmutableDigestCache} up to date as bean seals immutable chunks (plan §9, S2a).
 *
 * <p>Each {@link #tick()} appends at most {@code maxChunksPerTick} (1..2) newly sealed chunks via
 * {@link IncrementalTrioDigester#extend(ImmutableDb, ImmutableDigestCache, long)}, so a tick never
 * reconstructs a backlog. A closed channel (an interrupt delivered during cache I/O closes the
 * {@code FileChannel} for good) is recovered by reopening the cache through the {@link CacheOpener}
 * and retrying once, unless the thread is still interrupted, in which case the stale cache is
 * dropped and the next tick reopens it. Any other I/O failure, and any refusal on reopen,
 * propagates unchanged (fail closed).
 *
 * <p>A permanent wedge ({@link GateState#STORE_STARTS_AT_OR_AFTER_NEXT_CHUNK}) is logged once at
 * WARNING with {@link IncrementalTrioDigester#gateClosedReason}; the one-shot re-arms when the gate
 * opens again. The class owns no thread and keeps no committed state beyond the cache itself.
 *
 * <p><b>Readers must go through this object.</b> It implements {@link ImmutableDigestCache} as a
 * synchronized read-through view of the LIVE cache (opened on demand), so S2b passes the extender
 * itself to {@code new CdbMessageBuilder(extender)}. A reader that kept the instance it was first
 * given would hold the closed cache after a reopen, and a second instance would never see this
 * class's appends ({@code FileImmutableDigestCache} keeps {@code contiguousFrom0} in memory).
 * {@link #append} is refused: only {@link #tick()} writes. Read methods wrap an open failure in
 * {@link UncheckedIOException}, as the file cache does for its own I/O.
 */
public final class CdbCacheExtender implements ImmutableDigestCache {

  private static final System.Logger LOG = System.getLogger(CdbCacheExtender.class.getName());

  /** Opens (or reopens) the persistent cache, e.g. {@code FileImmutableDigestCache.open}. */
  @FunctionalInterface
  public interface CacheOpener {
    ImmutableDigestCache open() throws IOException;
  }

  /**
   * @param appended chunks appended by this tick
   * @param gate the M6 gate state for the cache's next chunk after the tick
   */
  public record Result(int appended, GateState gate) {}

  private final ImmutableDb db;
  private final IncrementalTrioDigester digester;
  private final CacheOpener opener;
  private final int maxChunksPerTick;
  private final Consumer<String> warningSink;
  private ImmutableDigestCache cache;
  private boolean wedgeLogged;

  public CdbCacheExtender(
      ImmutableDb db, IncrementalTrioDigester digester, CacheOpener opener, int maxChunksPerTick) {
    this(db, digester, opener, maxChunksPerTick, msg -> LOG.log(System.Logger.Level.WARNING, msg));
  }

  CdbCacheExtender(
      ImmutableDb db,
      IncrementalTrioDigester digester,
      CacheOpener opener,
      int maxChunksPerTick,
      Consumer<String> warningSink) {
    if (db == null || digester == null || opener == null || warningSink == null) {
      throw new IllegalArgumentException("db, digester, opener and warningSink must not be null");
    }
    if (maxChunksPerTick < 1 || maxChunksPerTick > 2) {
      throw new IllegalArgumentException("maxChunksPerTick must be 1..2: " + maxChunksPerTick);
    }
    this.db = db;
    this.digester = digester;
    this.opener = opener;
    this.maxChunksPerTick = maxChunksPerTick;
    this.warningSink = warningSink;
  }

  /** One bounded extension step; see the class comment. */
  public synchronized Result tick() throws IOException {
    if (cache == null) {
      cache = opener.open();
    }
    long before = cache.contiguousFrom0();
    int appended;
    try {
      appended = digester.extend(db, cache, maxChunksPerTick);
    } catch (IOException e) {
      if (!isClosedChannel(e)) {
        throw e;
      }
      discardCache();
      if (Thread.currentThread().isInterrupted()) {
        throw e; // a retry would close the fresh channel again; the next tick reopens
      }
      cache = opener.open();
      // The failed call may have committed chunks before the channel died. The retry gets only what
      // is left of this tick's budget, and the report counts the whole tick.
      long committed = cache.contiguousFrom0() - before;
      long remaining = maxChunksPerTick - committed;
      if (remaining > 0) {
        digester.extend(db, cache, remaining);
      }
      appended = (int) (cache.contiguousFrom0() - before);
    }
    GateState gate = digester.gateState(db, cache);
    if (gate == GateState.STORE_STARTS_AT_OR_AFTER_NEXT_CHUNK) {
      if (!wedgeLogged) {
        wedgeLogged = true;
        warningSink.accept(
            "cdb-cache-extender: " + digester.gateClosedReason(db, cache).orElse("gate closed"));
      }
    } else {
      wedgeLogged = false;
    }
    return new Result(appended, gate);
  }

  private ImmutableDigestCache live() {
    try {
      if (cache == null) {
        cache = opener.open();
      }
      return cache;
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Override
  public synchronized Optional<byte[]> digest(long fileNo, DigestKind kind) {
    try {
      return live().digest(fileNo, kind);
    } catch (RuntimeException e) {
      throw dropIfClosed(e);
    }
  }

  /** Always refused: only {@link #tick()} appends. */
  @Override
  public void append(long chunkNo, Trio trio) {
    throw new UnsupportedOperationException("CdbCacheExtender.tick() is the only writer");
  }

  @Override
  public synchronized long contiguousFrom0() {
    return live().contiguousFrom0();
  }

  @Override
  public synchronized byte[] merkleRoot(long upTo) {
    try {
      return live().merkleRoot(upTo);
    } catch (RuntimeException e) {
      throw dropIfClosed(e);
    }
  }

  /**
   * A closed channel on the read path leaves a dead cache that {@link #tick()} would not notice
   * (with no chunk to append, no cache I/O happens): drop it so the next call reopens. The failure
   * itself still propagates.
   */
  private RuntimeException dropIfClosed(RuntimeException e) {
    if (isClosedChannel(e)) {
      discardCache();
    }
    return e;
  }

  private void discardCache() {
    ImmutableDigestCache old = cache;
    cache = null;
    if (old instanceof AutoCloseable c) {
      try {
        c.close();
      } catch (Exception ignored) {
        // already unusable; reopening below is the recovery
      }
    }
  }

  private static boolean isClosedChannel(Throwable t) {
    for (Throwable c = t; c != null; c = c.getCause()) {
      if (c instanceof ClosedChannelException) {
        return true;
      }
    }
    return false;
  }
}
