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

import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.StorageException;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Rollback-aware provider API for a live UTxO stored as verbatim Conway TxOut CBOR.
 *
 * <p>The supplied {@link Path} is an opaque store root. No run, bloom, manifest, mapping, or
 * provider-engine type crosses this facade. Reads return owned byte arrays. Mutations accept only
 * immutable, facade-owned block deltas and are bounded by {@link
 * Settings#maximumChangesPerBlock()}.
 *
 * <p>One thread becomes the writer on the first apply, rollback, or checkpoint and remains the
 * writer for the facade's lifetime. Other threads may read concurrently; an attempted mutation from
 * another thread fails explicitly. The undo journal is bounded by {@link
 * Settings#maximumRollbackBlocks()}. Only blocks evicted beyond that window become eligible for a
 * durable flush, so a restart reopens at the returned {@link Checkpoint#durablePoint()} and the
 * consumer deterministically replays newer blocks.
 */
public final class RollbackUtxoStore implements AutoCloseable {

  private final Settings settings;
  private final Optional<Point> basePoint;
  private final Deque<Undo> history = new ArrayDeque<>();
  private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();

  private volatile LsmUtxoStore store;
  private volatile Thread writer;
  private Point tip;
  private Point settledPoint;
  private int sinceFlush;

  private RollbackUtxoStore(LsmUtxoStore store, Settings settings, Optional<Point> basePoint) {
    this.store = Objects.requireNonNull(store, "store");
    this.settings = settings;
    this.basePoint = basePoint;
    this.tip = basePoint.orElse(null);
    this.settledPoint = basePoint.orElse(null);
  }

  /**
   * Create a new empty store or reopen an existing durable store, exactly as selected by {@link
   * Settings#mode()}.
   *
   * <p>{@link OpenMode#CREATE_NEW} rejects every pre-existing filesystem entry at {@code root}; it
   * never wipes. {@link OpenMode#OPEN_EXISTING} requires a non-symbolic-link directory with a
   * provider manifest and never creates a replacement for missing state.
   */
  public static RollbackUtxoStore createOrOpen(Path root, Settings settings) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(settings, "settings");
    return switch (settings.mode()) {
      case CREATE_NEW -> createNew(root, settings);
      case OPEN_EXISTING -> openExisting(root, settings);
    };
  }

  /**
   * Stream a trusted snapshot base into a new store without materialising it on the Java heap.
   *
   * <p>The settings must select {@link OpenMode#CREATE_NEW} and their restore point must equal
   * {@code basePoint}. The iterator is pulled synchronously before this method returns; each
   * facade-owned output is copied into the provider's immutable base run. A pre-existing root is
   * rejected rather than wiped.
   */
  public static RollbackUtxoStore bootstrap(
      Path root, Settings settings, Point basePoint, Iterator<CreatedOutput> outputs) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(basePoint, "basePoint");
    Objects.requireNonNull(outputs, "outputs");
    if (settings.mode() != OpenMode.CREATE_NEW) {
      throw new InvalidStoreRootException("bootstrap requires CREATE_NEW settings");
    }
    if (!settings.restorePoint().equals(Optional.of(basePoint))) {
      throw new IllegalArgumentException("bootstrap restore point must equal basePoint");
    }
    if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new InvalidStoreRootException("bootstrap requires an absent store root");
    }
    Iterator<UtxoRun.Entry> providerEntries =
        new Iterator<>() {
          @Override
          public boolean hasNext() {
            return outputs.hasNext();
          }

          @Override
          public UtxoRun.Entry next() {
            CreatedOutput output = Objects.requireNonNull(outputs.next(), "output");
            OutputRef reference = output.reference();
            return UtxoRun.Entry.of(
                reference.transactionId(), reference.index(), output.txOutCbor());
          }
        };
    try {
      return new RollbackUtxoStore(
          LsmUtxoStore.bootstrap(
              root, BloomFilter.DEFAULT_BITS_PER_KEY, providerEntries, basePoint.slot()),
          settings,
          Optional.of(basePoint));
    } catch (IOException failure) {
      throw new CorruptStoreException("bootstrapping UTxO store failed", failure);
    } catch (StorageException failure) {
      throw new CorruptStoreException("bootstrapping UTxO store failed", failure);
    } catch (IllegalStateException busy) {
      throw classifyOpenFailure("bootstrapping UTxO store failed", busy);
    }
  }

  private static RollbackUtxoStore createNew(Path root, Settings settings) {
    if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new InvalidStoreRootException("CREATE_NEW requires an absent store root");
    }
    try {
      return new RollbackUtxoStore(
          LsmUtxoStore.create(root, BloomFilter.DEFAULT_BITS_PER_KEY),
          settings,
          settings.restorePoint());
    } catch (IOException failure) {
      throw new CorruptStoreException("creating UTxO store failed", failure);
    } catch (StorageException failure) {
      throw new CorruptStoreException("creating UTxO store failed", failure);
    } catch (IllegalStateException busy) {
      throw classifyOpenFailure("creating UTxO store failed", busy);
    }
  }

  private static RollbackUtxoStore openExisting(Path root, Settings settings) {
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new InvalidStoreRootException(
          "OPEN_EXISTING requires a non-symbolic-link store directory");
    }
    Path manifest = root.resolve("MANIFEST");
    if (!Files.isRegularFile(manifest, LinkOption.NOFOLLOW_LINKS)) {
      throw new CorruptStoreException("existing UTxO store has no regular provider manifest");
    }
    try {
      LsmUtxoStore opened = LsmUtxoStore.open(root, BloomFilter.DEFAULT_BITS_PER_KEY);
      long highestFlushedSlot = opened.highestFlushedSlot();
      Optional<Point> restore = settings.restorePoint();
      if ((restore.isEmpty() && highestFlushedSlot != -1)
          || (restore.isPresent() && restore.orElseThrow().slot() != highestFlushedSlot)) {
        opened.close();
        throw new CorruptStoreException("restore point does not match the durable UTxO frontier");
      }
      return new RollbackUtxoStore(opened, settings, restore);
    } catch (IOException failure) {
      throw new CorruptStoreException("opening UTxO store failed", failure);
    } catch (StorageException failure) {
      throw new CorruptStoreException("opening UTxO store failed", failure);
    } catch (CorruptStoreException failure) {
      throw failure;
    } catch (IllegalStateException busy) {
      throw classifyOpenFailure("opening UTxO store failed", busy);
    }
  }

  private static IllegalStateException classifyOpenFailure(
      String message, IllegalStateException failure) {
    return failure.getMessage() != null && failure.getMessage().contains("locked by another")
        ? new StoreBusyException(message, failure)
        : new CorruptStoreException(message, failure);
  }

  /** Whether opening must create an absent root or consume an existing durable root. */
  public enum OpenMode {
    CREATE_NEW,
    OPEN_EXISTING
  }

  /**
   * Resource and lifecycle bounds.
   *
   * @param mode fail-closed create or reopen selection
   * @param restorePoint durable point supplied by the consumer's checkpoint metadata; empty only
   *     when the provider manifest's highest flushed slot is {@code -1}
   * @param maximumRollbackBlocks maximum number of block undo records held in memory
   * @param flushEveryBlocks flush cadence after at least one point has left the rollback window
   * @param maximumChangesPerBlock upper bound on spends plus creates in one apply
   */
  public record Settings(
      OpenMode mode,
      Optional<Point> restorePoint,
      int maximumRollbackBlocks,
      int flushEveryBlocks,
      int maximumChangesPerBlock) {
    public Settings {
      Objects.requireNonNull(mode, "mode");
      restorePoint =
          Objects.requireNonNull(restorePoint, "restorePoint")
              .map(point -> new Point(point.slot(), point.hash()));
      if (maximumRollbackBlocks < 1 || maximumRollbackBlocks > 1_000_000) {
        throw new IllegalArgumentException("maximumRollbackBlocks must be in [1,1000000]");
      }
      if (flushEveryBlocks < 1 || flushEveryBlocks > 1_000_000) {
        throw new IllegalArgumentException("flushEveryBlocks must be in [1,1000000]");
      }
      if (maximumChangesPerBlock < 1 || maximumChangesPerBlock > 10_000_000) {
        throw new IllegalArgumentException("maximumChangesPerBlock must be in [1,10000000]");
      }
    }
  }

  /** A chain point. Hash bytes are copied at construction and access. */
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
  }

  /** A transaction output reference. Transaction-id bytes are copied at construction and access. */
  public record OutputRef(byte[] transactionId, long index) {
    public OutputRef {
      transactionId = fixedBytes(transactionId, 32, "transactionId");
      if (index < 0) {
        throw new IllegalArgumentException("index must be non-negative");
      }
    }

    @Override
    public byte[] transactionId() {
      return transactionId.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof OutputRef ref
          && index == ref.index
          && Arrays.equals(transactionId, ref.transactionId);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(index) + Arrays.hashCode(transactionId);
    }
  }

  /** One output created by a block, retaining its verbatim TxOut CBOR. */
  public record CreatedOutput(OutputRef reference, byte[] txOutCbor) {
    public CreatedOutput {
      Objects.requireNonNull(reference, "reference");
      txOutCbor = copyBytes(txOutCbor, "txOutCbor");
    }

    @Override
    public byte[] txOutCbor() {
      return txOutCbor.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof CreatedOutput output
          && reference.equals(output.reference)
          && Arrays.equals(txOutCbor, output.txOutCbor);
    }

    @Override
    public int hashCode() {
      return 31 * reference.hashCode() + Arrays.hashCode(txOutCbor);
    }
  }

  /** The complete UTxO delta for one followed block. */
  public record BlockChanges(
      Point point, List<OutputRef> spentOutputs, List<CreatedOutput> createdOutputs) {
    public BlockChanges {
      Objects.requireNonNull(point, "point");
      spentOutputs = immutableElements(spentOutputs, "spentOutputs");
      createdOutputs = immutableElements(createdOutputs, "createdOutputs");
    }
  }

  /** Result of an idempotent block apply. */
  public sealed interface ApplyResult permits Applied, AlreadyApplied {}

  /** A block delta was applied and is now the tip. */
  public record Applied(Point tip) implements ApplyResult {
    public Applied {
      Objects.requireNonNull(tip, "tip");
    }
  }

  /** The exact point was already the current tip, so no mutation was repeated. */
  public record AlreadyApplied(Point tip) implements ApplyResult {
    public AlreadyApplied {
      Objects.requireNonNull(tip, "tip");
    }
  }

  /** Result of a bounded rollback request. */
  public sealed interface RollbackResult permits RolledBack, AlreadyAt, OutsideWindow {}

  /** The store deterministically replayed undo records back to the requested tip. */
  public record RolledBack(Point tip) implements RollbackResult {
    public RolledBack {
      Objects.requireNonNull(tip, "tip");
    }
  }

  /** The requested point was already the current tip. */
  public record AlreadyAt(Point tip) implements RollbackResult {
    public AlreadyAt {
      Objects.requireNonNull(tip, "tip");
    }
  }

  /** The requested point is deeper than the retained undo window or otherwise unknown. */
  public record OutsideWindow(Point requested, Optional<Point> oldestRollbackPoint)
      implements RollbackResult {
    public OutsideWindow {
      Objects.requireNonNull(requested, "requested");
      oldestRollbackPoint = Objects.requireNonNull(oldestRollbackPoint, "oldestRollbackPoint");
    }
  }

  /** Durable UTxO frontier to persist beside the consumer's chain checkpoint. */
  public record Checkpoint(Optional<Point> durablePoint, long highestFlushedSlot) {
    public Checkpoint {
      durablePoint = Objects.requireNonNull(durablePoint, "durablePoint");
      if (highestFlushedSlot < -1) {
        throw new IllegalArgumentException("highestFlushedSlot must be at least -1");
      }
      if ((durablePoint.isEmpty() && highestFlushedSlot != -1)
          || (durablePoint.isPresent()
              && durablePoint.orElseThrow().slot() != highestFlushedSlot)) {
        throw new IllegalArgumentException("durable point must match highestFlushedSlot");
      }
    }
  }

  /** Bounded status snapshot without provider-engine diagnostics. */
  public record Status(
      Optional<Point> basePoint,
      Optional<Point> tip,
      Optional<Point> settledPoint,
      int rollbackDepth,
      int maximumRollbackBlocks,
      long volatileEntries,
      long volatileApproximateBytes,
      long highestFlushedSlot) {
    public Status {
      Objects.requireNonNull(basePoint, "basePoint");
      Objects.requireNonNull(tip, "tip");
      Objects.requireNonNull(settledPoint, "settledPoint");
    }
  }

  /** Resolve one output as owned verbatim TxOut CBOR, or empty when spent/unknown. */
  public Optional<byte[]> lookup(OutputRef reference) {
    Objects.requireNonNull(reference, "reference");
    lifecycle.readLock().lock();
    try {
      LsmUtxoStore current = current();
      return current.get(reference.transactionId(), reference.index()).map(bytes -> bytes.clone());
    } catch (StorageException failure) {
      throw new CorruptStoreException("UTxO lookup failed", failure);
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  /** Apply one bounded block delta, recording an exact inverse in the rollback window. */
  public ApplyResult apply(BlockChanges changes) {
    Objects.requireNonNull(changes, "changes");
    lifecycle.writeLock().lock();
    try {
      LsmUtxoStore current = current();
      claimWriter();
      if (tip != null && tip.equals(changes.point())) {
        return new AlreadyApplied(tip);
      }
      if (tip != null && changes.point().slot() <= tip.slot()) {
        throw new InvalidChangesException("new point must be strictly after the current tip");
      }
      validate(changes, current);

      Undo undo = applyInto(changes, current);
      history.addLast(undo);
      while (history.size() > settings.maximumRollbackBlocks()) {
        settledPoint = history.removeFirst().point();
      }
      tip = changes.point();
      sinceFlush++;
      if (settledPoint != null
          && sinceFlush >= settings.flushEveryBlocks()
          && current.highestFlushedSlot() < settledPoint.slot()) {
        flush(current, settledPoint.slot());
        sinceFlush = 0;
      }
      return new Applied(tip);
    } finally {
      lifecycle.writeLock().unlock();
    }
  }

  /** Roll back to a known point still represented by the bounded undo journal or base. */
  public RollbackResult rollbackTo(Point point) {
    Objects.requireNonNull(point, "point");
    lifecycle.writeLock().lock();
    try {
      LsmUtxoStore current = current();
      claimWriter();
      if (tip != null && tip.equals(point)) {
        return new AlreadyAt(tip);
      }
      boolean known =
          basePoint.filter(point::equals).isPresent()
              || history.stream().anyMatch(undo -> undo.point().equals(point));
      if (!known) {
        return new OutsideWindow(
            point, history.isEmpty() ? basePoint : Optional.of(history.peekFirst().point()));
      }
      while (!history.isEmpty() && !history.peekLast().point().equals(point)) {
        undo(history.removeLast(), current);
      }
      tip = point;
      return new RolledBack(tip);
    } finally {
      lifecycle.writeLock().unlock();
    }
  }

  /**
   * Durably flush the latest point outside the rollback window and return its restore metadata.
   *
   * <p>No rollbackable entry is flushed.
   */
  public Checkpoint checkpoint() {
    lifecycle.writeLock().lock();
    try {
      LsmUtxoStore current = current();
      claimWriter();
      if (settledPoint != null && current.highestFlushedSlot() < settledPoint.slot()) {
        flush(current, settledPoint.slot());
      }
      long highest = current.highestFlushedSlot();
      Optional<Point> durable =
          settledPoint != null && settledPoint.slot() == highest
              ? Optional.of(settledPoint)
              : basePoint.filter(point -> point.slot() == highest);
      return new Checkpoint(durable, highest);
    } finally {
      lifecycle.writeLock().unlock();
    }
  }

  /** Alias emphasizing that checkpointing is the only supported settled flush operation. */
  public Checkpoint flushSettled() {
    return checkpoint();
  }

  /** Current followed point, empty at origin. */
  public Optional<Point> tip() {
    lifecycle.readLock().lock();
    try {
      current();
      return Optional.ofNullable(tip);
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  /** Initial durable point supplied when this handle was opened, empty at origin. */
  public Optional<Point> basePoint() {
    lifecycle.readLock().lock();
    try {
      current();
      return basePoint;
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  /** Latest point that has left the rollback window, or the durable base before that. */
  public Optional<Point> settledPoint() {
    lifecycle.readLock().lock();
    try {
      current();
      return Optional.ofNullable(settledPoint);
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  /** Bounded operational status without exposing run/segment layout. */
  public Status status() {
    lifecycle.readLock().lock();
    try {
      LsmUtxoStore current = current();
      return new Status(
          basePoint,
          Optional.ofNullable(tip),
          Optional.ofNullable(settledPoint),
          history.size(),
          settings.maximumRollbackBlocks(),
          current.memtableSize(),
          current.memtableApproxBytes(),
          current.highestFlushedSlot());
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  /** Release mappings and the provider's single-root writer lease. Repeated close is a no-op. */
  @Override
  public void close() {
    lifecycle.writeLock().lock();
    try {
      LsmUtxoStore closing = store;
      if (closing == null) {
        return;
      }
      store = null;
      try {
        closing.close();
      } catch (StorageException failure) {
        throw new CorruptStoreException("closing UTxO store failed", failure);
      }
    } finally {
      lifecycle.writeLock().unlock();
    }
  }

  private void validate(BlockChanges changes, LsmUtxoStore current) {
    long count =
        Math.addExact((long) changes.spentOutputs().size(), changes.createdOutputs().size());
    if (count > settings.maximumChangesPerBlock()) {
      throw new InvalidChangesException(
          "block has " + count + " changes, maximum is " + settings.maximumChangesPerBlock());
    }
    Set<OutputRef> spends = new HashSet<>();
    for (OutputRef spent : changes.spentOutputs()) {
      if (!spends.add(spent)) {
        throw new InvalidChangesException("duplicate spent output " + spent);
      }
    }
    Set<OutputRef> creates = new HashSet<>();
    for (CreatedOutput created : changes.createdOutputs()) {
      if (!creates.add(created.reference())) {
        throw new InvalidChangesException("duplicate created output " + created.reference());
      }
      if (spends.contains(created.reference())) {
        throw new InvalidChangesException("one block cannot spend and create the same output");
      }
      UtxoLookup existing =
          current.lookup(created.reference().transactionId(), created.reference().index());
      if (!(existing instanceof UtxoLookup.Absent)) {
        throw new InvalidChangesException("created output reference already exists");
      }
    }
  }

  private static Undo applyInto(BlockChanges changes, LsmUtxoStore current) {
    Map<OutputRef, byte[]> removedCreates = new LinkedHashMap<>();
    List<OutputRef> addedSpends = new ArrayList<>();
    List<OutputRef> addedCreates = new ArrayList<>();
    for (OutputRef spent : changes.spentOutputs()) {
      UtxoLookup volatileValue = current.memtableGet(spent.transactionId(), spent.index());
      if (volatileValue instanceof UtxoLookup.Present present) {
        removedCreates.put(spent, present.value().clone());
        current.removeUnflushed(spent.transactionId(), spent.index());
      } else {
        current.delete(spent.transactionId(), spent.index(), changes.point().slot());
        addedSpends.add(spent);
      }
    }
    for (CreatedOutput created : changes.createdOutputs()) {
      current.put(
          created.reference().transactionId(),
          created.reference().index(),
          created.txOutCbor(),
          changes.point().slot());
      addedCreates.add(created.reference());
    }
    return new Undo(
        changes.point(),
        List.copyOf(addedCreates),
        Map.copyOf(removedCreates),
        List.copyOf(addedSpends));
  }

  private static void undo(Undo undo, LsmUtxoStore current) {
    for (OutputRef created : undo.addedCreates()) {
      current.removeUnflushed(created.transactionId(), created.index());
    }
    for (Map.Entry<OutputRef, byte[]> restored : undo.removedCreates().entrySet()) {
      OutputRef ref = restored.getKey();
      current.put(
          ref.transactionId(), ref.index(), restored.getValue().clone(), undo.point().slot());
    }
    for (OutputRef spent : undo.addedSpends()) {
      current.removeUnflushed(spent.transactionId(), spent.index());
    }
  }

  private static void flush(LsmUtxoStore current, long settledSlot) {
    try {
      current.flush(settledSlot);
      current.compactOnce();
    } catch (IOException | StorageException failure) {
      throw new CorruptStoreException("flushing settled UTxO failed", failure);
    }
  }

  private void claimWriter() {
    Thread caller = Thread.currentThread();
    if (writer == null) {
      writer = caller;
    } else if (writer != caller) {
      throw new WrongWriterException(
          "UTxO mutations belong to one writer thread for the facade lifetime");
    }
  }

  private LsmUtxoStore current() {
    LsmUtxoStore current = store;
    if (current == null) {
      throw new ClosedStoreException("UTxO store is closed");
    }
    return current;
  }

  private record Undo(
      Point point,
      List<OutputRef> addedCreates,
      Map<OutputRef, byte[]> removedCreates,
      List<OutputRef> addedSpends) {}

  private static <T> List<T> immutableElements(List<T> values, String label) {
    Objects.requireNonNull(values, label);
    for (T value : values) {
      Objects.requireNonNull(value, label + " element");
    }
    return List.copyOf(values);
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

  /** The selected create/open mode does not match the filesystem root. */
  public static final class InvalidStoreRootException extends IllegalArgumentException {
    public InvalidStoreRootException(String message) {
      super(message);
    }
  }

  /** On-disk state is missing required metadata or violates a provider invariant. */
  public static final class CorruptStoreException extends IllegalStateException {
    public CorruptStoreException(String message) {
      super(message);
    }

    public CorruptStoreException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Another process or facade already owns the root's single-writer lease. */
  public static final class StoreBusyException extends IllegalStateException {
    public StoreBusyException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** A mutation came from a thread other than the facade's established writer. */
  public static final class WrongWriterException extends IllegalStateException {
    public WrongWriterException(String message) {
      super(message);
    }
  }

  /** A block delta is ambiguous, out of order, duplicate, or exceeds its configured bound. */
  public static final class InvalidChangesException extends IllegalArgumentException {
    public InvalidChangesException(String message) {
      super(message);
    }
  }

  /** An operation was attempted after the provider released its store handle. */
  public static final class ClosedStoreException extends IllegalStateException {
    public ClosedStoreException(String message) {
      super(message);
    }
  }
}
