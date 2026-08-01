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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * Rollback-aware provider facade for a live UTxO stored as verbatim Conway TxOut CBOR.
 *
 * <p>The durable LSM contains exactly the settled frontier. Newer deltas remain in the bounded
 * rollback deque and are layered over that frontier for reads. When the deque exceeds its
 * configured depth, only its oldest delta is applied and flushed durably. Consequently a
 * checkpoint/reopen always restores one exact chain point and the consumer can replay every newer
 * delta without observing coalesced future state.
 */
public final class RollbackUtxoStore implements AutoCloseable {

  private static final byte[] NO_DELTA_FINGERPRINT = new byte[32];

  private final Path root;
  private final RollbackUtxoStoreSupport.RootGuard rootGuard;
  private final Settings settings;
  private final ChainPoint basePoint;
  private final Deque<AppliedDelta> volatileHistory = new ArrayDeque<>();
  private final ReentrantReadWriteLock lifecycle = new ReentrantReadWriteLock();

  private LsmUtxoStore durable;
  private Thread writer;
  private ChainPoint tip;
  private ChainPoint settledPoint;
  private byte[] settledFingerprint;
  private boolean poisoned;

  private RollbackUtxoStore(
      Path root,
      RollbackUtxoStoreSupport.RootGuard rootGuard,
      LsmUtxoStore durable,
      Settings settings,
      ChainPoint basePoint,
      ChainPoint settledPoint,
      byte[] settledFingerprint) {
    this.root = Objects.requireNonNull(root, "root");
    this.rootGuard = Objects.requireNonNull(rootGuard, "rootGuard");
    this.durable = Objects.requireNonNull(durable, "durable");
    this.settings = Objects.requireNonNull(settings, "settings");
    this.basePoint = Objects.requireNonNull(basePoint, "basePoint");
    this.tip = settledPoint;
    this.settledPoint = settledPoint;
    this.settledFingerprint = settledFingerprint.clone();
  }

  /**
   * Create an empty origin store or reopen an exact durable frontier.
   *
   * <p>Create-new never manufactures a non-origin restore point. A non-origin initial state must be
   * supplied through {@link #bootstrap}.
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
   * Build a new exact snapshot base with bounded heap, fan-in, output count, and temporary bytes.
   *
   * <p>All work happens in one provider-owned sibling directory. The parent must be private to the
   * service account, and cooperative Bean publishers are serialized by a parent lock. Java/POSIX
   * cannot exclude a hostile same-UID process that ignores that lock. Within this explicit threat
   * model, only a completely built store is atomically published to {@code root}; a failed source
   * or violated bound leaves {@code root} absent.
   */
  public static RollbackUtxoStore bootstrap(
      Path root,
      Settings settings,
      Point basePoint,
      long declaredOutputCount,
      Iterator<CreatedOutput> outputs) {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(settings, "settings");
    Objects.requireNonNull(basePoint, "basePoint");
    Objects.requireNonNull(outputs, "outputs");
    if (settings.mode() != OpenMode.CREATE_NEW) {
      throw new InvalidStoreRootException("bootstrap requires CREATE_NEW settings");
    }
    if (!settings.restorePoint().equals(basePoint)) {
      throw new IllegalArgumentException("bootstrap restore point must equal basePoint");
    }
    Path absolute = root.toAbsolutePath().normalize();
    Path parent = absolute.getParent();
    if (parent == null || absolute.getFileName() == null) {
      throw new InvalidStoreRootException("bootstrap root must have a parent and file name");
    }
    if (Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) {
      throw new InvalidStoreRootException("bootstrap requires an absent store root");
    }

    RollbackUtxoStoreSupport.PreparedBootstrap prepared = null;
    LsmUtxoStore stagingStore = null;
    try {
      prepared =
          RollbackUtxoStoreSupport.prepareBootstrap(
              parent,
              absolute.getFileName().toString(),
              outputs,
              declaredOutputCount,
              settings.bootstrapLimits());
      stagingStore =
          LsmUtxoStore.bootstrapSorted(
              prepared.secureDirectory(),
              BloomFilter.DEFAULT_BITS_PER_KEY,
              prepared.sortedEntries(),
              prepared.outputCount(),
              basePoint.slot());
      RollbackUtxoStoreSupport.writeMetadata(
          prepared.secureDirectory(),
          new RollbackUtxoStoreSupport.ChainMetadata(
              settings.chainIdentity(), basePoint, basePoint, NO_DELTA_FINGERPRINT));
      stagingStore.close();
      stagingStore = null;
      prepared.publish();
      prepared = null;
      return openExisting(
          absolute,
          new Settings(
              OpenMode.OPEN_EXISTING,
              settings.chainIdentity(),
              basePoint,
              settings.maximumRollbackBlocks(),
              settings.maximumChangesPerBlock(),
              settings.bootstrapLimits()));
    } catch (InvalidStoreRootException
        | InvalidBootstrapException
        | UnsafeCleanupException failure) {
      throw failure;
    } catch (RuntimeException failure) {
      throw new InvalidBootstrapException("bootstrapping UTxO store failed", failure);
    } catch (IOException failure) {
      throw new InvalidBootstrapException("bootstrapping UTxO store failed", failure);
    } finally {
      if (stagingStore != null) {
        try {
          stagingStore.close();
        } catch (RuntimeException ignored) {
          // The primary bootstrap failure remains authoritative; owned staging cleanup follows.
        }
      }
      if (prepared != null) {
        prepared.close();
      }
    }
  }

  private static RollbackUtxoStore createNew(Path root, Settings settings) {
    if (!(settings.restorePoint() instanceof Origin)) {
      throw new InvalidStoreRootException(
          "CREATE_NEW cannot manufacture a non-origin durable restore point");
    }
    if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new InvalidStoreRootException("CREATE_NEW requires an absent store root");
    }
    Path absolute = root.toAbsolutePath().normalize();
    Path parent = absolute.getParent();
    if (parent == null || absolute.getFileName() == null) {
      throw new InvalidStoreRootException("store root must have a parent and file name");
    }
    RollbackUtxoStoreSupport.PreparedBootstrap prepared = null;
    LsmUtxoStore stagingStore = null;
    try {
      prepared =
          RollbackUtxoStoreSupport.prepareBootstrap(
              parent,
              absolute.getFileName().toString(),
              List.<CreatedOutput>of().iterator(),
              0,
              settings.bootstrapLimits());
      stagingStore =
          LsmUtxoStore.create(prepared.secureDirectory(), BloomFilter.DEFAULT_BITS_PER_KEY);
      RollbackUtxoStoreSupport.writeMetadata(
          prepared.secureDirectory(),
          new RollbackUtxoStoreSupport.ChainMetadata(
              settings.chainIdentity(), Origin.INSTANCE, Origin.INSTANCE, NO_DELTA_FINGERPRINT));
      stagingStore.close();
      stagingStore = null;
      prepared.publish();
      prepared = null;
      return openExisting(
          absolute,
          new Settings(
              OpenMode.OPEN_EXISTING,
              settings.chainIdentity(),
              Origin.INSTANCE,
              settings.maximumRollbackBlocks(),
              settings.maximumChangesPerBlock(),
              settings.bootstrapLimits()));
    } catch (InvalidStoreRootException
        | InvalidBootstrapException
        | UnsafeCleanupException failure) {
      throw failure;
    } catch (IOException | StorageException failure) {
      throw new CorruptStoreException("creating UTxO store failed", failure);
    } catch (IllegalStateException busy) {
      throw classifyOpenFailure("creating UTxO store failed", busy);
    } finally {
      if (stagingStore != null) {
        try {
          stagingStore.close();
        } catch (RuntimeException ignored) {
          // The primary creation failure remains authoritative; owned staging cleanup follows.
        }
      }
      if (prepared != null) {
        prepared.close();
      }
    }
  }

  private static RollbackUtxoStore openExisting(Path root, Settings settings) {
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new InvalidStoreRootException(
          "OPEN_EXISTING requires a non-symbolic-link store directory");
    }
    Path absolute = root.toAbsolutePath().normalize();
    RollbackUtxoStoreSupport.RootGuard guard = null;
    LsmUtxoStore opened = null;
    try {
      guard = RollbackUtxoStoreSupport.openRoot(absolute);
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.OPEN_AFTER_ROOT_CHECK);
      guard.requireOwned();
      guard.requireRegular(LsmUtxoStore.LOCK_FILE);
      guard.requireRegular(Manifest.FILE);
      guard.requireRegular(RollbackUtxoStoreSupport.METADATA_FILE);
      if (guard.exists(RollbackUtxoStoreSupport.TRANSITION_FILE)) {
        guard.requireRegular(RollbackUtxoStoreSupport.TRANSITION_FILE);
      }
      if (guard.exists(RollbackUtxoStoreSupport.TRANSITION_TEMP_FILE)) {
        guard.requireRegular(RollbackUtxoStoreSupport.TRANSITION_TEMP_FILE);
      }
      if (guard.exists(RollbackUtxoStoreSupport.METADATA_TEMP_FILE)) {
        guard.requireRegular(RollbackUtxoStoreSupport.METADATA_TEMP_FILE);
      }
      Manifest providerManifest = Manifest.read(guard);
      boolean manifestTemporary = Manifest.inspectTemporary(guard);
      guard.validateManifestFiles(providerManifest);
      RollbackUtxoStoreSupport.RecoveryInspection inspection =
          RollbackUtxoStoreSupport.inspectRecovery(
              guard, settings.chainIdentity(), providerManifest.highestFlushedSlot());
      opened =
          LsmUtxoStore.open(
              guard, BloomFilter.DEFAULT_BITS_PER_KEY, providerManifest, manifestTemporary);
      guard.requireOwned();
      guard.validateManifestFiles(providerManifest);
      RollbackUtxoStoreSupport.ChainMetadata metadata =
          RollbackUtxoStoreSupport.recoverTransition(guard, inspection);
      if (!metadata.chainIdentity().equals(settings.chainIdentity())) {
        throw new CorruptStoreException("provider metadata belongs to another chain");
      }
      if (!metadata.settledPoint().equals(settings.restorePoint())) {
        throw new CorruptStoreException("requested restore point does not match provider metadata");
      }
      guard.requireOwned();
      long expectedSlot = slotOf(metadata.settledPoint());
      if (opened.highestFlushedSlot() != expectedSlot) {
        opened.close();
        throw new CorruptStoreException(
            "provider manifest does not match exact durable metadata frontier");
      }
      guard.refreshManifestFiles(Manifest.read(guard));
      return new RollbackUtxoStore(
          absolute,
          guard,
          opened,
          settings,
          metadata.basePoint(),
          metadata.settledPoint(),
          metadata.settledDeltaFingerprint());
    } catch (IOException | StorageException failure) {
      if (opened != null) {
        opened.close();
      }
      if (guard != null) {
        guard.close();
      }
      throw new CorruptStoreException("opening UTxO store failed", failure);
    } catch (CorruptStoreException failure) {
      if (opened != null) {
        opened.close();
      }
      if (guard != null) {
        guard.close();
      }
      throw failure;
    } catch (IllegalStateException busy) {
      if (opened != null) {
        opened.close();
      }
      if (guard != null) {
        guard.close();
      }
      throw classifyOpenFailure("opening UTxO store failed", busy);
    }
  }

  private static IllegalStateException classifyOpenFailure(
      String message, IllegalStateException failure) {
    return failure.getMessage() != null && failure.getMessage().contains("locked by another")
        ? new StoreBusyException(message, failure)
        : new CorruptStoreException(message, failure);
  }

  /** Resolve one output from the volatile delta overlay over the settled durable frontier. */
  public Optional<byte[]> lookup(OutputRef reference) {
    Objects.requireNonNull(reference, "reference");
    lifecycle.readLock().lock();
    try {
      LsmUtxoStore current = current();
      Iterator<AppliedDelta> newestFirst = volatileHistory.descendingIterator();
      while (newestFirst.hasNext()) {
        BlockChanges changes = newestFirst.next().changes();
        for (CreatedOutput created : changes.createdOutputs()) {
          if (created.reference().equals(reference)) {
            return Optional.of(created.txOutCbor());
          }
        }
        if (changes.spentOutputs().contains(reference)) {
          return Optional.empty();
        }
      }
      return current.get(reference.transactionId(), reference.index()).map(byte[]::clone);
    } catch (StorageException failure) {
      throw new CorruptStoreException("UTxO lookup failed", failure);
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  /** Apply one exact, predecessor-linked delta to the bounded volatile chain suffix. */
  public ApplyResult apply(BlockChanges changes) {
    Objects.requireNonNull(changes, "changes");
    lifecycle.writeLock().lock();
    try {
      LsmUtxoStore current = current();
      claimWriter();
      byte[] fingerprint = RollbackUtxoStoreSupport.fingerprint(changes);
      if (changes.point().equals(tip)) {
        AppliedDelta last = volatileHistory.peekLast();
        boolean exactVolatile =
            last != null
                && last.changes().equals(changes)
                && Arrays.equals(last.fingerprint(), fingerprint);
        boolean exactSettled =
            last == null
                && changes.point().equals(settledPoint)
                && Arrays.equals(settledFingerprint, fingerprint);
        if (exactVolatile || exactSettled) {
          return new AlreadyApplied(changes.point());
        }
        throw new InvalidChangesException(
            "same-point redelivery does not match the full applied delta");
      }
      if (!changes.predecessor().equals(tip)) {
        throw new InvalidChangesException("block predecessor does not equal the current tip");
      }
      if (changes.point().slot() <= slotOf(changes.predecessor())) {
        throw new InvalidChangesException("new point must be strictly after its predecessor");
      }
      validate(changes, current);
      volatileHistory.addLast(new AppliedDelta(changes, fingerprint));
      tip = changes.point();
      while (volatileHistory.size() > settings.maximumRollbackBlocks()) {
        AppliedDelta oldest = volatileHistory.getFirst();
        try {
          settle(current, oldest);
        } catch (RuntimeException failure) {
          poisoned = true;
          throw failure;
        }
        volatileHistory.removeFirst();
      }
      return new Applied(changes.point());
    } finally {
      lifecycle.writeLock().unlock();
    }
  }

  /** Roll back to an exact retained chain point, including origin until it becomes settled away. */
  public RollbackResult rollbackTo(ChainPoint point) {
    Objects.requireNonNull(point, "point");
    lifecycle.writeLock().lock();
    try {
      current();
      claimWriter();
      if (tip.equals(point)) {
        return new AlreadyAt(point);
      }
      if (!isRetained(point)) {
        return new OutsideWindow(point, settledPoint);
      }
      while (!tip.equals(point)) {
        AppliedDelta removed = volatileHistory.removeLast();
        tip = removed.changes().predecessor();
      }
      return new RolledBack(point);
    } finally {
      lifecycle.writeLock().unlock();
    }
  }

  /** Return the exact provider-owned durable frontier; no volatile state is flushed. */
  public Checkpoint checkpoint() {
    lifecycle.writeLock().lock();
    try {
      current();
      claimWriter();
      return new Checkpoint(settings.chainIdentity(), settledPoint, slotOf(settledPoint));
    } finally {
      lifecycle.writeLock().unlock();
    }
  }

  /** Alias emphasizing that only deltas already outside the rollback window are durable. */
  public Checkpoint flushSettled() {
    return checkpoint();
  }

  /** Current followed chain point. */
  public ChainPoint tip() {
    lifecycle.readLock().lock();
    try {
      current();
      return tip;
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  /** Initial snapshot base, explicitly origin for an empty store. */
  public ChainPoint basePoint() {
    lifecycle.readLock().lock();
    try {
      current();
      return basePoint;
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  /** Exact durable rollback floor. */
  public ChainPoint settledPoint() {
    lifecycle.readLock().lock();
    try {
      current();
      return settledPoint;
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  /** Bounded facade-owned operational status. */
  public Status status() {
    lifecycle.readLock().lock();
    try {
      current();
      return new Status(
          basePoint,
          tip,
          settledPoint,
          volatileHistory.size(),
          settings.maximumRollbackBlocks(),
          settings.maximumChangesPerBlock(),
          slotOf(settledPoint));
    } finally {
      lifecycle.readLock().unlock();
    }
  }

  /** Release mappings and the root writer lease. Repeated close is a no-op. */
  @Override
  public void close() {
    lifecycle.writeLock().lock();
    try {
      LsmUtxoStore closing = durable;
      if (closing == null) {
        return;
      }
      durable = null;
      try {
        closing.close();
      } catch (StorageException failure) {
        throw new CorruptStoreException("closing UTxO store failed", failure);
      } finally {
        rootGuard.close();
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
        throw new InvalidChangesException("duplicate spent output");
      }
    }
    Set<OutputRef> creates = new HashSet<>();
    for (CreatedOutput created : changes.createdOutputs()) {
      if (!creates.add(created.reference())) {
        throw new InvalidChangesException("duplicate created output");
      }
      if (spends.contains(created.reference())) {
        throw new InvalidChangesException("one block cannot spend and create the same output");
      }
      if (everCreated(created.reference(), current)) {
        throw new InvalidChangesException("created output reference already exists");
      }
    }
  }

  private boolean everCreated(OutputRef reference, LsmUtxoStore current) {
    for (AppliedDelta delta : volatileHistory) {
      if (delta.changes().createdOutputs().stream()
          .anyMatch(created -> created.reference().equals(reference))) {
        return true;
      }
    }
    return !(current.lookup(reference.transactionId(), reference.index())
        instanceof UtxoLookup.Absent);
  }

  private boolean isRetained(ChainPoint point) {
    if (point.equals(settledPoint)) {
      return true;
    }
    for (AppliedDelta delta : volatileHistory) {
      if (delta.changes().point().equals(point)) {
        return true;
      }
    }
    return false;
  }

  private void settle(LsmUtxoStore current, AppliedDelta delta) {
    BlockChanges changes = delta.changes();
    if (!changes.predecessor().equals(settledPoint)) {
      throw new CorruptStoreException("volatile history is discontinuous at durable frontier");
    }
    RollbackUtxoStoreSupport.Transition transition =
        new RollbackUtxoStoreSupport.Transition(
            settings.chainIdentity(),
            basePoint,
            settledPoint,
            settledFingerprint,
            changes.point(),
            delta.fingerprint());
    try {
      rootGuard.requireOwned();
      rootGuard.validateManifestFiles(Manifest.read(rootGuard));
      RollbackUtxoStoreSupport.writeTransition(rootGuard, transition);
      rootGuard.requireOwned();
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.BEFORE_LSM);
      rootGuard.requireOwned();
      for (OutputRef spent : changes.spentOutputs()) {
        current.delete(spent.transactionId(), spent.index(), changes.point().slot());
      }
      for (CreatedOutput created : changes.createdOutputs()) {
        current.put(
            created.reference().transactionId(),
            created.reference().index(),
            created.txOutCbor(),
            changes.point().slot());
      }
      current.flush(changes.point().slot());
      rootGuard.requireOwned();
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.BEFORE_COMPACTION);
      current.compactOnce();
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_COMPACTION);
      rootGuard.requireOwned();
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.BEFORE_PROMOTION);
      RollbackUtxoStoreSupport.writeMetadata(
          rootGuard,
          new RollbackUtxoStoreSupport.ChainMetadata(
              settings.chainIdentity(), basePoint, changes.point(), delta.fingerprint()));
      rootGuard.requireOwned();
      RollbackUtxoStoreSupport.fault(RollbackUtxoStoreSupport.FaultPoint.AFTER_PROMOTION);
      RollbackUtxoStoreSupport.completeTransition(rootGuard);
      rootGuard.requireOwned();
      Manifest committedManifest = Manifest.read(rootGuard);
      if (committedManifest.highestFlushedSlot() != changes.point().slot()) {
        throw new CorruptStoreException("settlement manifest does not identify the promoted point");
      }
      rootGuard.refreshManifestFiles(committedManifest);
    } catch (IOException | StorageException failure) {
      throw new CorruptStoreException("settling UTxO delta failed", failure);
    }
    settledPoint = changes.point();
    settledFingerprint = delta.fingerprint().clone();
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
    if (durable == null) {
      throw new ClosedStoreException("UTxO store is closed");
    }
    if (poisoned) {
      throw new CorruptStoreException(
          "UTxO store is unusable after a failed durable frontier transition");
    }
    rootGuard.requireOwned();
    return durable;
  }

  private static long slotOf(ChainPoint point) {
    return point instanceof Point block ? block.slot() : -1;
  }

  private record AppliedDelta(BlockChanges changes, byte[] fingerprint) {
    private AppliedDelta {
      Objects.requireNonNull(changes, "changes");
      fingerprint = fixedBytes(fingerprint, 32, "fingerprint");
    }

    @Override
    public byte[] fingerprint() {
      return fingerprint.clone();
    }
  }

  /** Whether opening must create an absent root or consume an existing durable root. */
  public enum OpenMode {
    CREATE_NEW,
    OPEN_EXISTING
  }

  /** Stable chain identity persisted by the provider (for example a genesis/configuration hash). */
  public record ChainIdentity(byte[] identifier) {
    public ChainIdentity {
      identifier = fixedBytes(identifier, 32, "identifier");
    }

    @Override
    public byte[] identifier() {
      return identifier.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ChainIdentity identity
          && Arrays.equals(identifier, identity.identifier);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(identifier);
    }
  }

  /** Explicit origin or an exact slot-and-hash chain point. */
  public sealed interface ChainPoint permits Origin, Point {}

  /** Explicit chain origin. */
  public enum Origin implements ChainPoint {
    INSTANCE
  }

  /** Exact non-origin chain point. Hash bytes are owned. */
  public record Point(long slot, byte[] hash) implements ChainPoint {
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

  /** Resource, lineage, rollback, and bootstrap bounds. */
  public record Settings(
      OpenMode mode,
      ChainIdentity chainIdentity,
      ChainPoint restorePoint,
      int maximumRollbackBlocks,
      int maximumChangesPerBlock,
      BootstrapLimits bootstrapLimits) {
    public Settings {
      Objects.requireNonNull(mode, "mode");
      Objects.requireNonNull(chainIdentity, "chainIdentity");
      Objects.requireNonNull(restorePoint, "restorePoint");
      Objects.requireNonNull(bootstrapLimits, "bootstrapLimits");
      if (maximumRollbackBlocks < 1 || maximumRollbackBlocks > 1_000_000) {
        throw new IllegalArgumentException("maximumRollbackBlocks must be in [1,1000000]");
      }
      if (maximumChangesPerBlock < 1 || maximumChangesPerBlock > 10_000_000) {
        throw new IllegalArgumentException("maximumChangesPerBlock must be in [1,10000000]");
      }
    }
  }

  /** Hard bounds for external snapshot sorting and staging. */
  public record BootstrapLimits(
      long maximumOutputs,
      int maximumChunkOutputs,
      int maximumMergeFanIn,
      long maximumTemporaryBytes) {
    public BootstrapLimits {
      if (maximumOutputs < 0) {
        throw new IllegalArgumentException("maximumOutputs must be non-negative");
      }
      if (maximumChunkOutputs < 1) {
        throw new IllegalArgumentException("maximumChunkOutputs must be positive");
      }
      if (maximumMergeFanIn < 2) {
        throw new IllegalArgumentException("maximumMergeFanIn must be at least two");
      }
      if (maximumTemporaryBytes < 1) {
        throw new IllegalArgumentException("maximumTemporaryBytes must be positive");
      }
    }
  }

  /** A transaction output reference. Transaction-id bytes are owned. */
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
      return other instanceof OutputRef reference
          && index == reference.index
          && Arrays.equals(transactionId, reference.transactionId);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(index) + Arrays.hashCode(transactionId);
    }
  }

  /** One output created by a block, retaining verbatim owned TxOut CBOR. */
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

  /** The complete, predecessor-linked UTxO delta for one followed block. */
  public record BlockChanges(
      Point point,
      ChainPoint predecessor,
      List<OutputRef> spentOutputs,
      List<CreatedOutput> createdOutputs) {
    public BlockChanges {
      Objects.requireNonNull(point, "point");
      Objects.requireNonNull(predecessor, "predecessor");
      spentOutputs = immutableElements(spentOutputs, "spentOutputs");
      createdOutputs = immutableElements(createdOutputs, "createdOutputs");
    }
  }

  /** Result of an idempotent block apply. */
  public sealed interface ApplyResult permits Applied, AlreadyApplied {}

  /** One delta was appended. */
  public record Applied(Point tip) implements ApplyResult {}

  /** The exact full delta was already the current tip. */
  public record AlreadyApplied(Point tip) implements ApplyResult {}

  /** Result of a bounded rollback request. */
  public sealed interface RollbackResult permits RolledBack, AlreadyAt, OutsideWindow {}

  /** The volatile suffix was discarded back to this point. */
  public record RolledBack(ChainPoint tip) implements RollbackResult {}

  /** The requested point already was the tip. */
  public record AlreadyAt(ChainPoint tip) implements RollbackResult {}

  /** The requested point is below the exact durable rollback floor or is foreign. */
  public record OutsideWindow(ChainPoint requested, ChainPoint settledFloor)
      implements RollbackResult {}

  /** Exact durable provider frontier to persist beside a consumer checkpoint. */
  public record Checkpoint(
      ChainIdentity chainIdentity, ChainPoint durablePoint, long highestFlushedSlot) {
    public Checkpoint {
      Objects.requireNonNull(chainIdentity, "chainIdentity");
      Objects.requireNonNull(durablePoint, "durablePoint");
      if (highestFlushedSlot != slotOf(durablePoint)) {
        throw new IllegalArgumentException("durable point must match highestFlushedSlot");
      }
    }
  }

  /** Bounded operational status without provider-engine types. */
  public record Status(
      ChainPoint basePoint,
      ChainPoint tip,
      ChainPoint settledPoint,
      int rollbackDepth,
      int maximumRollbackBlocks,
      int maximumChangesPerBlock,
      long highestFlushedSlot) {}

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

  /** Snapshot input or a configured bootstrap bound is invalid. */
  public static final class InvalidBootstrapException extends IllegalArgumentException {
    public InvalidBootstrapException(String message) {
      super(message);
    }

    public InvalidBootstrapException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** A replaced staging inode made automatic cleanup unsafe. */
  public static final class UnsafeCleanupException extends IllegalStateException {
    public UnsafeCleanupException(String message) {
      super(message);
    }

    public UnsafeCleanupException(String message, Throwable cause) {
      super(message, cause);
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

  /** Another process or facade owns the store root. */
  public static final class StoreBusyException extends IllegalStateException {
    public StoreBusyException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** A mutation came from a thread other than the established writer. */
  public static final class WrongWriterException extends IllegalStateException {
    public WrongWriterException(String message) {
      super(message);
    }
  }

  /** A delta is ambiguous, out of order, duplicate, or exceeds its configured bound. */
  public static final class InvalidChangesException extends IllegalArgumentException {
    public InvalidChangesException(String message) {
      super(message);
    }
  }

  /** An operation was attempted after close. */
  public static final class ClosedStoreException extends IllegalStateException {
    public ClosedStoreException(String message) {
      super(message);
    }
  }
}
