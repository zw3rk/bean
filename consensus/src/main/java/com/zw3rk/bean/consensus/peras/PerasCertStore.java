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
package com.zw3rk.bean.consensus.peras;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Durable cert DB: validated {@link PerasCert}s indexed by round, with arrival times, a
 * published {@link PerasWeightSnapshot}, and the corrected on-chain (VR-1B) membership check.
 *
 * <p><b>Canonical selection &amp; {@code MultipleWinnersInRound}.</b> At most one cert per round
 * is canonical — the first accepted (deterministic across restarts because the append log
 * replays in arrival order). A second, distinct valid cert for the same round never crashes the
 * node: {@link #addCert(PerasCert, long)} returns a {@link AddOutcome.Status#DUPLICATE_WINNER}
 * outcome, records a {@link DuplicateWinnerAlert} (deduplicated by {@code (round, rejected)},
 * detail list bounded to {@value #MAX_RETAINED_DUPLICATE_ALERTS} entries, exact total in {@link
 * #duplicateWinnerCount()}), and keeps the canonical cert (and therefore the weight snapshot)
 * unchanged. Canonical certs pruned below the settled tip are retained in a pruned-round
 * history so a pruned round can never be split-brained by a conflicting later winner.
 *
 * <p><b>VR-1B fix (upstream {@code PerasCertDB/Impl.hs} volatile-GC fallthrough).</b> {@link
 * #hasCertOnChain(PerasRoundNo, PointContains, PointContains, long)} never treats "boosted slot
 * below the immutable tip" as proof of on-chain membership: points at or below the settled tip
 * are checked with {@code immutableContains.test(slot, hash)} and must additionally be at or
 * before the candidate slot, so a cert boosting an unadopted fork below {@code immTipSlot}
 * correctly returns {@code false}.
 *
 * <p><b>Weight snapshot publishing / lock discipline.</b> All internal state is guarded by a
 * private {@code stateLock}; the snapshot is published inside it, but the {@code
 * onWeightSnapshotChanged} callback is always invoked strictly OUTSIDE {@code stateLock}
 * (capture-then-invoke), eliminating the AB-BA deadlock against followers holding their own
 * locks while querying this store. During {@link #open} the callback is installed only after
 * the replayed snapshot is published, so it never fires before {@code open} returns.
 *
 * <p><b>Arrival time.</b> {@code arrivalRelativeNanos} is durable, chain-relative time:
 * nanoseconds elapsed since genesis {@code SystemStart}, matching upstream {@code RelativeTime}
 * (mapped to slots via the hard-fork wallclock-to-slot schedule for VR-1A). It is supplied by
 * the caller; there is deliberately no {@code System.nanoTime()} default — that JVM-local clock
 * would be meaningless after a restart.
 *
 * <p><b>Persistence.</b> Append-only CRC32C-framed log ({@code CERT} records carrying {@code
 * arrivalRelativeNanos + cert CBOR}, {@code PRUNE} records carrying the settled slot), fsync
 * before in-memory publication, torn-tail truncation on open but fail-closed {@link IOException}
 * (no truncation) on mid-file corruption, and an atomic {@link #compact()} rewrite. Single-writer
 * lock, fail-closed (same caveat as {@link PerasOwnVoteWal}).
 */
public final class PerasCertStore implements AutoCloseable {

  /** Maximum retained {@code MultipleWinnersInRound} alert details (exact total is counted). */
  static final int MAX_RETAINED_DUPLICATE_ALERTS = 256;

  /** A point-membership probe ({@code volatileDb}/{@code immutableDb} contains {@code (slot, hash)}). */
  @FunctionalInterface
  public interface PointContains {
    boolean test(long slot, byte[] hash);
  }

  /**
   * A stored cert with its durable chain-relative arrival time (nanoseconds since genesis
   * {@code SystemStart}, upstream {@code RelativeTime}).
   */
  public record StoredCert(PerasCert cert, long arrivalRelativeNanos) {
    public StoredCert {
      Objects.requireNonNull(cert, "cert");
    }

    public PerasRoundNo roundNo() {
      return cert.roundNo();
    }
  }

  /** Alert recorded (never thrown) when a second distinct cert arrives for a held round. */
  public record DuplicateWinnerAlert(
      PerasRoundNo roundNo, PerasCert canonical, PerasCert rejected, long arrivalRelativeNanos) {}

  /** Typed outcome of {@link #addCert(PerasCert, long)}; peer duplicates never throw. */
  public record AddOutcome(Status status, PerasCert canonicalCert, boolean multipleWinnersInRound) {
    public enum Status {
      ADDED,
      DUPLICATE_IDENTICAL,
      /** A second distinct cert for this round: alert recorded, canonical cert kept. */
      DUPLICATE_WINNER
    }

    public AddOutcome {
      Objects.requireNonNull(status, "status");
      Objects.requireNonNull(canonicalCert, "canonicalCert");
    }
  }

  static final String DATA_FILE = "peras-certs.dat";
  static final String LOCK_FILE = "peras-cert-store.lock";
  private static final int MAGIC = 0x50435254; // "PCRT"
  private static final byte TYPE_CERT = 1;
  private static final byte TYPE_PRUNE = 2;

  /** Guards all internal state below; callbacks are invoked strictly outside this lock. */
  final Object stateLock = new Object();

  private final Path dir;
  private final Path dataPath;
  private final PerasParams params;
  private final FileChannel lockChannel;
  private final Path lockCanonicalPath;
  private final FileLock lock;
  private FileChannel dataChannel; // guarded by stateLock
  private final NavigableMap<PerasRoundNo, StoredCert> byRound = new TreeMap<>();
  private final NavigableMap<PerasRoundNo, StoredCert> prunedHistory = new TreeMap<>();
  private final Deque<DuplicateWinnerAlert> duplicateWinners = new ArrayDeque<>();
  private final Set<String> duplicateWinnerKeys = new HashSet<>();
  private final AtomicLong duplicateWinnerCount = new AtomicLong();
  private final AtomicBoolean tainted = new AtomicBoolean();
  private StoredCert latestCertSeen; // retained across prunes (upstream status flips, cert stays)
  private volatile boolean immTipKnown;
  private volatile long immTipSlot;
  private volatile PerasWeightSnapshot weightSnapshot = PerasWeightSnapshot.EMPTY;
  private volatile Runnable onWeightSnapshotChanged;
  private boolean closed; // guarded by stateLock

  private PerasCertStore(
      Path dir,
      PerasParams params,
      FileChannel lockChannel,
      Path lockCanonicalPath,
      FileLock lock,
      FileChannel ch) {
    this.dir = dir;
    this.dataPath = dir.resolve(DATA_FILE);
    this.params = params;
    this.lockChannel = lockChannel;
    this.lockCanonicalPath = lockCanonicalPath;
    this.lock = lock;
    this.dataChannel = ch;
  }

  /** Open with no snapshot-change callback (install one via {@link #setOnWeightSnapshotChanged}). */
  public static PerasCertStore open(Path dir, PerasParams params) throws IOException {
    return open(dir, params, null);
  }

  /** Open the durable store in {@code dir}, rebuilding index + weight snapshot before returning. */
  public static PerasCertStore open(Path dir, PerasParams params, Runnable onWeightSnapshotChanged)
      throws IOException {
    Objects.requireNonNull(dir, "dir");
    Objects.requireNonNull(params, "params");
    Files.createDirectories(dir);
    PerasWalSupport.LockRegistration registration =
        PerasWalSupport.openLockChannel(dir, LOCK_FILE);
    FileChannel lockChannel = registration.channel();
    FileLock lock;
    try {
      lock = PerasWalSupport.acquireLock(lockChannel, dir.resolve(LOCK_FILE));
    } catch (IOException | RuntimeException e) {
      try {
        lockChannel.close();
      } catch (IOException closeFailure) {
        e.addSuppressed(closeFailure);
      } finally {
        PerasWalSupport.releaseLockRegistration(registration.canonicalPath());
      }
      throw e;
    }
    Path dataPath = dir.resolve(DATA_FILE);
    FileChannel dataChannel =
        FileChannel.open(
            dataPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    try {
      PerasCertStore store =
          new PerasCertStore(
              dir, params, lockChannel, registration.canonicalPath(), lock, dataChannel);
      // Unconditional once on open: fsyncs a directory entry a prior crash may have left unsynced.
      PerasWalSupport.syncDir(dir);
      PerasWalSupport.Scan scan = PerasWalSupport.scan(dataChannel, MAGIC);
      if (scan.lastGoodOffset() < dataChannel.size()) {
        dataChannel.truncate(scan.lastGoodOffset());
        dataChannel.force(true);
      }
      for (byte[] payload : scan.payloads()) {
        store.replay(payload);
      }
      synchronized (store.stateLock) {
        store.recomputeSnapshotLocked();
      }
      // Install the callback strictly AFTER the replayed snapshot is published: no callback
      // during open(), and a callback reading currentPerasSnapshot() never races startup.
      store.onWeightSnapshotChanged = onWeightSnapshotChanged;
      return store;
    } catch (IOException | RuntimeException e) {
      closeSuppressing(e, dataChannel);
      closeSuppressing(e, lock);
      closeSuppressing(e, lockChannel);
      PerasWalSupport.releaseLockRegistration(registration.canonicalPath());
      throw e;
    }
  }

  private static void closeSuppressing(Throwable primary, AutoCloseable resource) {
    try {
      resource.close();
    } catch (Exception closeFailure) {
      primary.addSuppressed(closeFailure);
    }
  }

  private void replay(byte[] payload) throws IOException {
    if (payload.length < 1) {
      throw new IOException("peras cert log record too short");
    }
    byte type = payload[0];
    if (type == TYPE_CERT) {
      if (payload.length < 1 + 8 + 1) {
        throw new IOException("peras cert record too short");
      }
      ByteBuffer buf = ByteBuffer.wrap(payload, 1, payload.length - 1);
      long arrivalRelativeNanos = buf.getLong();
      byte[] certBytes = new byte[buf.remaining()];
      buf.get(certBytes);
      PerasCert cert;
      try {
        cert = PerasCert.decode(certBytes);
      } catch (RuntimeException undecodable) {
        throw new IOException("peras cert log record undecodable", undecodable);
      }
      synchronized (stateLock) {
        applyCertLocked(new StoredCert(cert, arrivalRelativeNanos));
      }
    } else if (type == TYPE_PRUNE) {
      if (payload.length != 1 + 8) {
        throw new IOException("peras cert prune record malformed");
      }
      long slot = ByteBuffer.wrap(payload, 1, 8).getLong();
      synchronized (stateLock) {
        applyPruneLocked(slot);
      }
    } else {
      throw new IOException("peras cert log record type unknown: " + type);
    }
  }

  private void ensureOpenLocked() {
    if (closed) {
      throw new IllegalStateException("PerasCertStore is closed");
    }
  }

  private void ensureNotTaintedLocked() throws IOException {
    if (tainted.get()) {
      throw new IOException(
          "peras cert store is tainted by a failed append; reopen/recovery required before further mutation");
    }
  }

  private boolean isSettledBelowImmTip(PerasCert cert) {
    if (!immTipKnown) {
      return false;
    }
    PerasBoostedBlock boosted = cert.boostedBlock();
    if (boosted.isOrigin()) {
      return true; // Origin slot is below any settled slot (upstream GC parity)
    }
    return Long.compareUnsigned(boosted.point().orElseThrow().slot(), immTipSlot) < 0;
  }

  /** Read-only duplicate/conflict check; {@code null} means the cert is new. Caller holds lock. */
  private AddOutcome checkAddLocked(StoredCert stored) {
    PerasRoundNo round = stored.roundNo();
    StoredCert canonical = byRound.get(round);
    if (canonical == null) {
      canonical = prunedHistory.get(round);
    }
    if (canonical == null
        && latestCertSeen != null
        && latestCertSeen.roundNo().equals(round)) {
      canonical = latestCertSeen;
    }
    if (canonical == null) {
      return null;
    }
    if (canonical.cert().equals(stored.cert())) {
      return new AddOutcome(AddOutcome.Status.DUPLICATE_IDENTICAL, canonical.cert(), false);
    }
    return new AddOutcome(AddOutcome.Status.DUPLICATE_WINNER, canonical.cert(), true);
  }

  /** Record a duplicate-winner alert (deduped by {@code (round, rejected)}, list bounded). */
  private void recordDuplicateWinnerLocked(PerasCert canonical, StoredCert rejected) {
    String key =
        rejected.roundNo().unsignedValue()
            + ":"
            + HexFormat.of().formatHex(rejected.cert().encode());
    if (!duplicateWinnerKeys.add(key)) {
      return; // exact replay of a known conflict: counted once, retained once
    }
    duplicateWinnerCount.incrementAndGet();
    duplicateWinners.addLast(
        new DuplicateWinnerAlert(
            rejected.roundNo(), canonical, rejected.cert(), rejected.arrivalRelativeNanos()));
    while (duplicateWinners.size() > MAX_RETAINED_DUPLICATE_ALERTS) {
      duplicateWinners.pollFirst();
    }
  }

  /**
   * Insert a known-new cert. Already-settled certs (boosted slot below the settled tip) go to
   * the pruned-round history instead of {@code byRound} so their round can never be
   * split-brained. Returns whether the cert entered {@code byRound} (snapshot may change).
   */
  private boolean applyNewCertLocked(StoredCert stored) {
    PerasRoundNo round = stored.roundNo();
    if (latestCertSeen == null || round.compareTo(latestCertSeen.roundNo()) > 0) {
      latestCertSeen = stored;
    }
    if (isSettledBelowImmTip(stored.cert())) {
      prunedHistory.putIfAbsent(round, stored);
      return false;
    }
    byRound.put(round, stored);
    return true;
  }

  /** Replay-time apply: full check + insert/alert, no persistence. Caller holds lock. */
  private AddOutcome applyCertLocked(StoredCert stored) {
    AddOutcome preview = checkAddLocked(stored);
    if (preview != null) {
      if (preview.status() == AddOutcome.Status.DUPLICATE_WINNER) {
        recordDuplicateWinnerLocked(preview.canonicalCert(), stored);
      }
      return preview;
    }
    applyNewCertLocked(stored);
    return new AddOutcome(AddOutcome.Status.ADDED, stored.cert(), false);
  }

  private void applyPruneLocked(long slot) {
    if (immTipKnown && Long.compareUnsigned(slot, immTipSlot) < 0) {
      return; // non-monotonic prune regression: ignore (immTipSlot never moves backwards)
    }
    immTipKnown = true;
    immTipSlot = slot;
    List<PerasRoundNo> removedRounds = new ArrayList<>();
    Iterator<java.util.Map.Entry<PerasRoundNo, StoredCert>> it = byRound.entrySet().iterator();
    while (it.hasNext()) {
      var entry = it.next();
      if (isSettledBelowSlot(entry.getValue().cert(), slot)) {
        removedRounds.add(entry.getKey());
        prunedHistory.putIfAbsent(entry.getKey(), entry.getValue());
        it.remove();
      }
    }
    if (!removedRounds.isEmpty()) {
      // Expired rounds: prune their duplicate-winner detail/dedup state with them.
      duplicateWinners.removeIf(alert -> removedRounds.contains(alert.roundNo()));
      String prefix = null;
      for (PerasRoundNo round : removedRounds) {
        prefix = round.unsignedValue() + ":";
        final String p = prefix;
        duplicateWinnerKeys.removeIf(k -> k.startsWith(p));
      }
    }
    // latestCertSeen deliberately retained (point lookup for hasCertOnChain after GC).
  }

  private boolean isSettledBelowSlot(PerasCert cert, long slot) {
    PerasBoostedBlock boosted = cert.boostedBlock();
    if (boosted.isOrigin()) {
      return true;
    }
    return Long.compareUnsigned(boosted.point().orElseThrow().slot(), slot) < 0;
  }

  private long boostWeight() {
    long w = params.weight().value();
    return w < 0 ? Long.MAX_VALUE : w; // saturating snapshot only accepts non-negative
  }

  /**
   * Recompute and publish the snapshot inside the lock; returns the callback to invoke strictly
   * OUTSIDE the lock, or {@code null} when the fingerprint did not change / no callback set.
   */
  private Runnable recomputeSnapshotLocked() {
    PerasWeightSnapshot snapshot = PerasWeightSnapshot.EMPTY;
    long weight = boostWeight();
    for (StoredCert stored : byRound.values()) {
      snapshot = snapshot.addBoosted(stored.cert().boostedBlock(), weight);
    }
    if (immTipKnown) {
      snapshot = snapshot.pruneStrictlyBefore(immTipSlot);
    }
    PerasWeightSnapshot previous = weightSnapshot;
    weightSnapshot = snapshot;
    if (previous.fingerprint() != snapshot.fingerprint()) {
      return onWeightSnapshotChanged;
    }
    return null;
  }

  /** Install/replace the snapshot-change callback ({@code null} clears it). */
  public void setOnWeightSnapshotChanged(Runnable callback) {
    this.onWeightSnapshotChanged = callback;
  }

  /**
   * Add a validated cert. Durable-first with read-only checks before any mutation: duplicates
   * and conflicts are resolved against {@code byRound}, the pruned-round history and {@code
   * latestCertSeen} without mutating anything; a new cert is encoded and framed-appended (and
   * fsynced) BEFORE {@code byRound}/{@code latestCertSeen} change, so an {@link IOException}
   * leaves in-memory state untouched. {@code arrivalRelativeNanos} is durable chain-relative
   * time (ns since genesis {@code SystemStart}); there is no {@code System.nanoTime()} overload.
   */
  public AddOutcome addCert(PerasCert cert, long arrivalRelativeNanos) throws IOException {
    Objects.requireNonNull(cert, "cert");
    StoredCert stored = new StoredCert(cert, arrivalRelativeNanos);
    AddOutcome outcome;
    Runnable callback = null;
    synchronized (stateLock) {
      ensureOpenLocked();
      ensureNotTaintedLocked();
      AddOutcome preview = checkAddLocked(stored);
      if (preview != null) {
        if (preview.status() == AddOutcome.Status.DUPLICATE_WINNER) {
          recordDuplicateWinnerLocked(preview.canonicalCert(), stored);
        }
        outcome = preview;
      } else {
        byte[] certBytes = cert.encode();
        ByteBuffer payload = ByteBuffer.allocate(1 + 8 + certBytes.length);
        payload.put(TYPE_CERT);
        payload.putLong(arrivalRelativeNanos);
        payload.put(certBytes);
        PerasWalSupport.appendFramed(dataChannel, MAGIC, payload.array(), tainted);
        boolean inserted = applyNewCertLocked(stored);
        outcome = new AddOutcome(AddOutcome.Status.ADDED, stored.cert(), false);
        if (inserted) {
          callback = recomputeSnapshotLocked();
        }
      }
    }
    if (callback != null) {
      callback.run(); // strictly OUTSIDE stateLock: no AB-BA deadlock with followers
    }
    return outcome;
  }

  /**
   * Prune every cert whose boosted slot is strictly below the settled {@code immTipSlot}
   * (callers MUST pass {@code ImmutableDb}'s settled tip slot, never an earlier one — length-based
   * {@code k=2160} immutability is preserved by construction). Durably logged before applying;
   * non-monotonic regressions below the current settled tip are ignored. Pruned canonical certs
   * move to the pruned-round history (persisted by {@link #compact()}).
   */
  public void pruneStrictlyBefore(long immTipSlot) throws IOException {
    Runnable callback = null;
    synchronized (stateLock) {
      ensureOpenLocked();
      ensureNotTaintedLocked();
      if (this.immTipKnown && Long.compareUnsigned(immTipSlot, this.immTipSlot) < 0) {
        return; // monotonic guard: never move the settled tip backwards
      }
      ByteBuffer payload = ByteBuffer.allocate(1 + 8);
      payload.put(TYPE_PRUNE);
      payload.putLong(immTipSlot);
      PerasWalSupport.appendFramed(dataChannel, MAGIC, payload.array(), tainted);
      applyPruneLocked(immTipSlot);
      callback = recomputeSnapshotLocked();
    }
    if (callback != null) {
      callback.run(); // strictly OUTSIDE stateLock
    }
  }

  /**
   * Atomically rewrite the log: pruned-round history certs, then the {@code PRUNE} record for
   * the settled tip (if known), then surviving {@code byRound} certs — replaying this order
   * reconstructs {@code immTipSlot}, {@code latestCertSeen}, the pruned history and the snapshot
   * exactly. Temp file + {@code force(true)} + {@code ATOMIC_MOVE} (fail-closed, no non-atomic
   * fallback) + parent-directory fsync; in-memory state is unchanged by a successful rewrite.
   */
  public void compact() throws IOException {
    synchronized (stateLock) {
      ensureOpenLocked();
      ensureNotTaintedLocked();
      List<StoredCert> history = new ArrayList<>(prunedHistory.values());
      List<StoredCert> survivors = new ArrayList<>(byRound.values());
      boolean known = immTipKnown;
      long slot = immTipSlot;
      Path tmp = dir.resolve(DATA_FILE + ".compacting");
      boolean moved = false;
      try {
        try (FileChannel tmpChannel =
            FileChannel.open(
                tmp,
                StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE)) {
          long pos = 0L;
          for (StoredCert stored : history) {
            pos = writeCertPayload(tmpChannel, pos, stored);
          }
          if (known) {
            ByteBuffer payload = ByteBuffer.allocate(1 + 8);
            payload.put(TYPE_PRUNE);
            payload.putLong(slot);
            pos = writeFramed(tmpChannel, pos, payload.array());
          }
          for (StoredCert stored : survivors) {
            pos = writeCertPayload(tmpChannel, pos, stored);
          }
          tmpChannel.force(true);
        }
        dataChannel.close();
        Files.move(
            tmp, dataPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        moved = true;
        PerasWalSupport.syncDir(dir);
        dataChannel =
            FileChannel.open(
                dataPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
      } catch (IOException | RuntimeException e) {
        if (!moved) {
          try {
            Files.deleteIfExists(tmp);
          } catch (IOException cleanupFailure) {
            e.addSuppressed(cleanupFailure);
          }
        }
        if (!dataChannel.isOpen()) {
          try {
            dataChannel =
                FileChannel.open(
                    dataPath,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.READ,
                    StandardOpenOption.WRITE);
          } catch (IOException reopenFailure) {
            e.addSuppressed(reopenFailure);
            tainted.set(true);
          }
        }
        throw e;
      }
    }
  }

  private long writeCertPayload(FileChannel channel, long pos, StoredCert stored)
      throws IOException {
    byte[] certBytes = stored.cert().encode();
    ByteBuffer payload = ByteBuffer.allocate(1 + 8 + certBytes.length);
    payload.put(TYPE_CERT);
    payload.putLong(stored.arrivalRelativeNanos());
    payload.put(certBytes);
    return writeFramed(channel, pos, payload.array());
  }

  private long writeFramed(FileChannel channel, long pos, byte[] payload) throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(PerasWalSupport.frame(MAGIC, payload));
    long p = pos;
    while (buf.hasRemaining()) {
      int written = channel.write(buf, p);
      if (written <= 0) {
        throw new IOException("peras cert compaction write made no progress at offset " + p);
      }
      p += written;
    }
    return p;
  }

  /** The canonical cert for {@code roundNo}, if retained in the live index. */
  public Optional<StoredCert> cert(PerasRoundNo roundNo) {
    Objects.requireNonNull(roundNo, "roundNo");
    synchronized (stateLock) {
      ensureOpenLocked();
      return Optional.ofNullable(byRound.get(roundNo));
    }
  }

  /** Rounds currently retained (the upstream {@code certIds} snapshot). */
  public Set<PerasRoundNo> certIds() {
    synchronized (stateLock) {
      ensureOpenLocked();
      return Set.copyOf(byRound.keySet());
    }
  }

  /** Latest cert seen (max round), retained even after its point is pruned/GC'd. */
  public Optional<StoredCert> latestCertSeen() {
    synchronized (stateLock) {
      ensureOpenLocked();
      return Optional.ofNullable(latestCertSeen);
    }
  }

  /** Recorded {@code MultipleWinnersInRound} alerts (bounded detail ring), in arrival order. */
  public List<DuplicateWinnerAlert> duplicateWinners() {
    synchronized (stateLock) {
      ensureOpenLocked();
      return List.copyOf(duplicateWinners);
    }
  }

  /** Total {@code MultipleWinnersInRound} observations (metric surface). */
  public long duplicateWinnerCount() {
    return duplicateWinnerCount.get();
  }

  /** The settled immutable tip slot last pruned at, if any prune has happened. */
  public long immTipSlot() {
    return immTipSlot;
  }

  public boolean immTipKnown() {
    return immTipKnown;
  }

  /** Number of retained canonical certs. */
  public int size() {
    synchronized (stateLock) {
      ensureOpenLocked();
      return byRound.size();
    }
  }

  /** The current published weight snapshot (never null). */
  public PerasWeightSnapshot weightSnapshot() {
    return weightSnapshot;
  }

  /** Alias matching the follower/gate vocabulary. */
  public PerasWeightSnapshot snapshot() {
    return weightSnapshot;
  }

  /**
   * Corrected VR-1B on-chain check for the canonical cert of {@code roundNo} (falling back to
   * the pruned-round history, then the retained latest-seen cert when {@code roundNo} was
   * pruned): volatile points check {@code volatileContains}; points at/below the settled tip
   * check {@code immutableContains.test(slot, hash)} — NEVER a vacuous accept from {@code slot
   * < immTipSlot} alone. {@code Origin}-boosted certs are on every chain.
   */
  public boolean hasCertOnChain(
      PerasRoundNo roundNo, PointContains volatileContains, PointContains immutableContains) {
    return hasCertOnChain(roundNo, volatileContains, immutableContains, -1L);
  }

  /**
   * As {@link #hasCertOnChain(PerasRoundNo, PointContains, PointContains)} plus the candidate
   * bound: in the immutable branch the boosted point must also satisfy {@code
   * Long.compareUnsigned(point.slot(), candidateSlot) <= 0} (the candidate block must extend
   * the boosted block; upstream {@code View.hs}).
   */
  public boolean hasCertOnChain(
      PerasRoundNo roundNo,
      PointContains volatileContains,
      PointContains immutableContains,
      long candidateSlot) {
    Objects.requireNonNull(roundNo, "roundNo");
    Objects.requireNonNull(volatileContains, "volatileContains");
    Objects.requireNonNull(immutableContains, "immutableContains");
    synchronized (stateLock) {
      ensureOpenLocked();
      PerasCert cert = null;
      StoredCert stored = byRound.get(roundNo);
      if (stored == null) {
        stored = prunedHistory.get(roundNo);
      }
      if (stored == null
          && latestCertSeen != null
          && latestCertSeen.roundNo().equals(roundNo)) {
        stored = latestCertSeen;
      }
      if (stored != null) {
        cert = stored.cert();
      }
      if (cert == null) {
        return false;
      }
      PerasBoostedBlock boosted = cert.boostedBlock();
      if (boosted.isOrigin()) {
        return true;
      }
      PerasBoostedBlock.Point point = boosted.point().orElseThrow();
      byte[] hash = point.hash();
      if (volatileContains.test(point.slot(), hash)) {
        return true;
      }
      if (immTipKnown && Long.compareUnsigned(point.slot(), immTipSlot) <= 0) {
        return Long.compareUnsigned(point.slot(), candidateSlot) <= 0
            && immutableContains.test(point.slot(), hash);
      }
      return false;
    }
  }

  @Override
  public void close() throws IOException {
    FileChannel dataToClose;
    synchronized (stateLock) {
      if (closed) {
        return;
      }
      closed = true;
      dataToClose = dataChannel;
    }
    IOException failure = null;
    try {
      dataToClose.close();
    } catch (IOException e) {
      failure = e;
    }
    try {
      lock.release();
    } catch (IOException e) {
      if (failure == null) {
        failure = e;
      } else {
        failure.addSuppressed(e);
      }
    }
    try {
      lockChannel.close();
    } catch (IOException e) {
      if (failure == null) {
        failure = e;
      } else {
        failure.addSuppressed(e);
      }
    } finally {
      PerasWalSupport.releaseLockRegistration(lockCanonicalPath);
    }
    if (failure != null) {
      throw failure;
    }
  }
}
