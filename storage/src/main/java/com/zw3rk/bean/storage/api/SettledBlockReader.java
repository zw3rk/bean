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
import com.zw3rk.bean.storage.StorageException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Read-only provider API for Bean's settled block history.
 *
 * <p>The supplied {@link Path} is an opaque store root. Consumers never see the provider's segment
 * layout, offsets, mapped storage, or engine types. Blocks are returned as facade-owned immutable
 * values: every byte array is copied at the boundary and again by its accessor.
 *
 * <p>A {@link Cursor} is an immutable block-number position. Reading it returns either {@link Next}
 * with the following cursor or an explicit {@link EndOfStream}; end-of-stream is never conflated
 * with corruption. The reader is read-only and owns its store handle until {@link #close()}.
 */
public final class SettledBlockReader implements AutoCloseable {

  /** Default maximum accepted settled-block count for a read-only open. */
  private static final long DEFAULT_MAX_BLOCKS = 1_000_000_000L;

  private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();
  private final Runnable beforeRead;
  private ImmutableDb store;

  private SettledBlockReader(ImmutableDb store, Runnable beforeRead) {
    this.store = Objects.requireNonNull(store, "store");
    this.beforeRead = Objects.requireNonNull(beforeRead, "beforeRead");
  }

  /** Open a settled store read-only with the default bounded block-count limit. */
  public static SettledBlockReader open(Path root) {
    return open(root, new Settings(DEFAULT_MAX_BLOCKS));
  }

  /** Open a settled store read-only under the supplied resource bound. */
  public static SettledBlockReader open(Path root, Settings settings) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(settings, "settings");
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new InvalidStoreRootException(
          "settled store root must be an existing non-symbolic-link directory");
    }
    try {
      return new SettledBlockReader(
          ImmutableDb.openReadOnly(root, settings.maximumBlocks()), () -> {});
    } catch (IllegalArgumentException corrupt) {
      throw new CorruptStoreException("settled store violates its opening invariants", corrupt);
    } catch (StorageException corrupt) {
      throw new CorruptStoreException("cannot open settled store", corrupt);
    }
  }

  static SettledBlockReader openForTest(Path root, Runnable beforeRead) {
    Objects.requireNonNull(beforeRead, "beforeRead");
    Objects.requireNonNull(root, "root");
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new InvalidStoreRootException(
          "settled store root must be an existing non-symbolic-link directory");
    }
    try {
      return new SettledBlockReader(ImmutableDb.openReadOnly(root, DEFAULT_MAX_BLOCKS), beforeRead);
    } catch (IllegalArgumentException | StorageException corrupt) {
      throw new CorruptStoreException("cannot open settled store", corrupt);
    }
  }

  /** Bounded read-only opening settings. */
  public record Settings(long maximumBlocks) {
    public Settings {
      if (maximumBlocks < 1 || maximumBlocks > DEFAULT_MAX_BLOCKS) {
        throw new IllegalArgumentException("maximumBlocks must be in [1,1000000000]");
      }
    }
  }

  /** A settled chain point. Hash bytes are copied at construction and access. */
  public record Point(long slot, byte[] hash) {
    public Point {
      if (slot < 0) {
        throw new IllegalArgumentException("slot must be non-negative");
      }
      hash = fixedBytes(hash, 32, "hash");
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Point point && slot == point.slot && Arrays.equals(hash, point.hash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(slot) + Arrays.hashCode(hash);
    }

    @Override
    public String toString() {
      return slot + ":" + HexFormat.of().formatHex(hash);
    }
  }

  /**
   * A settled block with verbatim header and whole-block CBOR.
   *
   * <p>All three byte arrays are copied at construction and access.
   */
  public record Block(long blockNumber, Point point, byte[] headerCbor, byte[] bodyCbor) {
    public Block {
      if (blockNumber < 0) {
        throw new IllegalArgumentException("blockNumber must be non-negative");
      }
      point = Objects.requireNonNull(point, "point");
      headerCbor = copyBytes(headerCbor, "headerCbor");
      bodyCbor = copyBytes(bodyCbor, "bodyCbor");
    }

    @Override
    public byte[] headerCbor() {
      return headerCbor.clone();
    }

    @Override
    public byte[] bodyCbor() {
      return bodyCbor.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Block block
          && blockNumber == block.blockNumber
          && point.equals(block.point)
          && Arrays.equals(headerCbor, block.headerCbor)
          && Arrays.equals(bodyCbor, block.bodyCbor);
    }

    @Override
    public int hashCode() {
      int result = 31 * Long.hashCode(blockNumber) + point.hashCode();
      result = 31 * result + Arrays.hashCode(headerCbor);
      return 31 * result + Arrays.hashCode(bodyCbor);
    }
  }

  /** Exact retained settled range without exposing provider offsets or segment layout. */
  public record Frontier(long blockCount, Optional<Point> first, Optional<Point> tip) {
    public Frontier {
      if (blockCount < 0) {
        throw new IllegalArgumentException("blockCount must be non-negative");
      }
      first = Objects.requireNonNull(first, "first");
      tip = Objects.requireNonNull(tip, "tip");
      if ((blockCount == 0) != first.isEmpty() || (blockCount == 0) != tip.isEmpty()) {
        throw new IllegalArgumentException("frontier endpoints must match blockCount");
      }
    }
  }

  /** Immutable position of the next block a cursor read will attempt. */
  public record Cursor(long nextBlockNumber) {
    public Cursor {
      if (nextBlockNumber < 0) {
        throw new IllegalArgumentException("nextBlockNumber must be non-negative");
      }
    }
  }

  /** Explicit result of a cursor read. */
  public sealed interface CursorRead
      permits Next, TerminalBlock, BeforeRetainedFloor, EndOfStream {}

  /** A cursor read produced one block and the immutable cursor following it. */
  public record Next(Block block, Cursor nextCursor) implements CursorRead {
    public Next {
      Objects.requireNonNull(block, "block");
      Objects.requireNonNull(nextCursor, "nextCursor");
      if (nextCursor.nextBlockNumber() != block.blockNumber() + 1) {
        throw new IllegalArgumentException("nextCursor must immediately follow block");
      }
    }
  }

  /** The final representable block-number value; no following cursor exists. */
  public record TerminalBlock(Block block) implements CursorRead {
    public TerminalBlock {
      Objects.requireNonNull(block, "block");
      if (block.blockNumber() != Long.MAX_VALUE) {
        throw new IllegalArgumentException("terminal block must have block number Long.MAX_VALUE");
      }
    }
  }

  /** The cursor precedes the first retained block rather than identifying missing history. */
  public record BeforeRetainedFloor(Cursor cursor, Cursor firstRetainedCursor)
      implements CursorRead {
    public BeforeRetainedFloor {
      Objects.requireNonNull(cursor, "cursor");
      Objects.requireNonNull(firstRetainedCursor, "firstRetainedCursor");
      if (cursor.nextBlockNumber() >= firstRetainedCursor.nextBlockNumber()) {
        throw new IllegalArgumentException("cursor must precede the retained floor");
      }
    }
  }

  /** The cursor is currently after the settled tip. */
  public record EndOfStream(Cursor cursor) implements CursorRead {
    public EndOfStream {
      Objects.requireNonNull(cursor, "cursor");
    }
  }

  /** Explicit result of positioning immediately after a point. */
  public sealed interface CursorAfter permits FollowingCursor, TerminalPoint, UnknownPoint {}

  /** The retained point has a representable following cursor. */
  public record FollowingCursor(Cursor cursor) implements CursorAfter {
    public FollowingCursor {
      Objects.requireNonNull(cursor, "cursor");
    }
  }

  /**
   * The retained point is block {@link Long#MAX_VALUE}, so no following cursor is representable.
   */
  public record TerminalPoint(Point point) implements CursorAfter {
    public TerminalPoint {
      Objects.requireNonNull(point, "point");
    }
  }

  /** The hash is absent or its retained slot does not match the requested point. */
  public record UnknownPoint(Point point) implements CursorAfter {
    public UnknownPoint {
      Objects.requireNonNull(point, "point");
    }
  }

  /** Number of retained settled blocks. */
  public long size() {
    return call(() -> current().size());
  }

  /** Retained count and exact first/tip points. */
  public Frontier frontier() {
    return call(
        () -> {
          ImmutableDb db = current();
          if (db.size() == 0) {
            return new Frontier(0, Optional.empty(), Optional.empty());
          }
          ImmutableDb.StoredBlock first =
              db.next(null)
                  .orElseThrow(
                      () -> new CorruptStoreException("non-empty store has no first block"));
          ImmutableDb.StoredBlock tip =
              db.tip()
                  .orElseThrow(() -> new CorruptStoreException("non-empty store has no tip block"));
          return new Frontier(
              db.size(),
              Optional.of(new Point(first.slotNo(), first.hash())),
              Optional.of(new Point(tip.slotNo(), tip.hash())));
        });
  }

  /** Read a retained block by block number. */
  public Optional<Block> read(long blockNumber) {
    if (blockNumber < 0) {
      throw new IllegalArgumentException("blockNumber must be non-negative");
    }
    return call(() -> current().atNumber(blockNumber).map(SettledBlockReader::copyBlock));
  }

  /** Read a retained block by header hash. */
  public Optional<Block> find(byte[] headerHash) {
    byte[] ownedHash = fixedBytes(headerHash, 32, "headerHash");
    return call(() -> current().get(ownedHash).map(SettledBlockReader::copyBlock));
  }

  /** Resolve a retained header hash without materialising its block bytes. */
  public OptionalLong blockNumber(byte[] headerHash) {
    byte[] ownedHash = fixedBytes(headerHash, 32, "headerHash");
    return call(() -> current().blockNo(ownedHash));
  }

  /** The first retained block, or empty for an empty store. */
  public Optional<Block> first() {
    return call(() -> current().next(null).map(SettledBlockReader::copyBlock));
  }

  /** The settled tip, or empty for an empty store. */
  public Optional<Block> tip() {
    return call(() -> current().tip().map(SettledBlockReader::copyBlock));
  }

  /** A cursor positioned at the first retained block, or zero for an empty store. */
  public Cursor firstCursor() {
    return call(
        () -> {
          ImmutableDb db = current();
          OptionalLong tip = db.tipNumber();
          return tip.isEmpty()
              ? new Cursor(0)
              : new Cursor(Math.subtractExact(tip.getAsLong(), Math.subtractExact(db.size(), 1)));
        });
  }

  /**
   * Position a cursor immediately after a retained point.
   *
   * <p>The result distinguishes a following cursor, the terminal block-number boundary, and an
   * unknown or slot-mismatched point.
   */
  public CursorAfter cursorAfter(Point point) {
    Objects.requireNonNull(point, "point");
    return call(
        () -> {
          ImmutableDb db = current();
          OptionalLong number = db.blockNo(point.hash());
          if (number.isEmpty()) {
            return new UnknownPoint(point);
          }
          Optional<ImmutableDb.StoredBlock> block = db.atNumber(number.getAsLong());
          if (block.isEmpty() || block.orElseThrow().slotNo() != point.slot()) {
            return new UnknownPoint(point);
          }
          return number.getAsLong() == Long.MAX_VALUE
              ? new TerminalPoint(point)
              : new FollowingCursor(new Cursor(number.getAsLong() + 1));
        });
  }

  /** Read the cursor, distinguishing a block from the current end of stream. */
  public CursorRead read(Cursor cursor) {
    Objects.requireNonNull(cursor, "cursor");
    return call(
        () -> {
          ImmutableDb db = current();
          OptionalLong tip = db.tipNumber();
          if (tip.isEmpty() || cursor.nextBlockNumber() > tip.getAsLong()) {
            return new EndOfStream(cursor);
          }
          long first = Math.subtractExact(tip.getAsLong(), Math.subtractExact(db.size(), 1));
          if (cursor.nextBlockNumber() < first) {
            return new BeforeRetainedFloor(cursor, new Cursor(first));
          }
          ImmutableDb.StoredBlock block =
              db.atNumber(cursor.nextBlockNumber())
                  .orElseThrow(
                      () ->
                          new CorruptStoreException(
                              "cursor points inside retained range but block is absent"));
          Block copied = copyBlock(block);
          if (copied.blockNumber() == Long.MAX_VALUE) {
            return new TerminalBlock(copied);
          }
          return new Next(copied, new Cursor(Math.addExact(copied.blockNumber(), 1)));
        });
  }

  /** Close the owned read-only handle. Repeated close is a no-op. */
  @Override
  public void close() {
    lifecycle.writeLock().lock();
    try {
      if (store == null) {
        return;
      }
      ImmutableDb closing = store;
      store = null;
      try {
        closing.close();
      } catch (StorageException failure) {
        throw new CorruptStoreException("closing settled store failed", failure);
      }
    } finally {
      lifecycle.writeLock().unlock();
    }
  }

  private ImmutableDb current() {
    if (store == null) {
      throw new ClosedStoreException("settled store is closed");
    }
    return store;
  }

  private <T> T call(Operation<T> operation) {
    lifecycle.readLock().lock();
    try {
      current();
      beforeRead.run();
      return operation.run();
    } catch (ClosedStoreException | CorruptStoreException failure) {
      throw failure;
    } catch (IllegalArgumentException malformed) {
      throw new CorruptStoreException("settled store contains a malformed value", malformed);
    } catch (StorageException failure) {
      throw new CorruptStoreException("settled store read failed", failure);
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  private static Block copyBlock(ImmutableDb.StoredBlock block) {
    return new Block(
        block.blockNo(), new Point(block.slotNo(), block.hash()), block.header(), block.body());
  }

  private static byte[] fixedBytes(byte[] bytes, int expected, String label) {
    byte[] copy = copyBytes(bytes, label);
    if (copy.length != expected) {
      throw new IllegalArgumentException(
          label + " must be " + expected + " bytes, got " + copy.length);
    }
    return copy;
  }

  private static byte[] copyBytes(byte[] bytes, String label) {
    return Objects.requireNonNull(bytes, label).clone();
  }

  @FunctionalInterface
  private interface Operation<T> {
    T run();
  }

  /** The supplied root is absent, symbolic, or not a directory. */
  public static final class InvalidStoreRootException extends IllegalArgumentException {
    public InvalidStoreRootException(String message) {
      super(message);
    }

    public InvalidStoreRootException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** The store could not be opened or read without violating its on-disk invariants. */
  public static final class CorruptStoreException extends IllegalStateException {
    public CorruptStoreException(String message) {
      super(message);
    }

    public CorruptStoreException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** An operation was attempted after the reader released its store handle. */
  public static final class ClosedStoreException extends IllegalStateException {
    public ClosedStoreException(String message) {
      super(message);
    }
  }
}
