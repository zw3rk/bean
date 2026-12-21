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
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Durable cert DB: validated {@link PerasCert}s indexed by round, with arrival times, a
 * published {@link PerasWeightSnapshot}, and the corrected on-chain (VR-1B) membership check.
 *
 * <p><b>Canonical selection &amp; {@code MultipleWinnersInRound}.</b> At most one cert per round
 * is canonical — the first accepted (deterministic across restarts because the append log
 * replays in arrival order). A second, distinct valid cert for the same round never crashes the
 * node: {@link #addCert(PerasCert, long)} returns a {@link AddOutcome.Status#DUPLICATE_WINNER}
 * outcome, records a {@link DuplicateWinnerAlert}, and keeps the canonical cert (and therefore
 * the weight snapshot) unchanged.
 *
 * <p><b>VR-1B fix (upstream {@code PerasCertDB/Impl.hs} volatile-GC fallthrough).</b> {@link
 * #hasCertOnChain(PerasRoundNo, PointContains, PointContains)} never treats "boosted slot below
 * the immutable tip" as proof of on-chain membership: points at or below the settled tip are
 * checked with {@code immutableContains.test(slot, hash)}, so a cert boosting an unadopted fork
 * below {@code immTipSlot} correctly returns {@code false}.
 *
 * <p><b>Weight snapshot publishing.</b> Every accepted cert and every {@link
 * #pruneStrictlyBefore(long)} atomically recomputes the immutable snapshot (pruned strictly at
 * the settled {@code immTipSlot} passed in — never earlier) and, when its fingerprint changed,
 * invokes the optional {@code onWeightSnapshotChanged} callback (wire it straight to {@code
 * MultiPeerFollower.onPerasWeightSnapshotChanged()}).
 *
 * <p><b>Persistence.</b> Append-only CRC32C-framed log ({@code CERT} records carrying
 * {@code arrivalNanos + cert CBOR}, {@code PRUNE} records carrying the settled slot), fsync
 * before in-memory publication, torn-tail truncation on open; reopening rebuilds the cert index
 * and the weight snapshot deterministically before any follower/gate reads it. Single-writer
 * lock, fail-closed (same caveat as {@link PerasOwnVoteWal}).
 */
public final class PerasCertStore implements AutoCloseable {

  /** A point-membership probe ({@code volatileDb}/{@code immutableDb} contains {@code (slot, hash)}). */
  @FunctionalInterface
  public interface PointContains {
    boolean test(long slot, byte[] hash);
  }

  /** A stored cert with its arrival time (monotonic nanos, upstream {@code RelativeTime}). */
  public record StoredCert(PerasCert cert, long arrivalNanos) {
    public StoredCert {
      Objects.requireNonNull(cert, "cert");
    }

    public PerasRoundNo roundNo() {
      return cert.roundNo();
    }
  }

  /** Alert recorded (never thrown) when a second distinct cert arrives for a held round. */
  public record DuplicateWinnerAlert(
      PerasRoundNo roundNo, PerasCert canonical, PerasCert rejected, long arrivalNanos) {}

  /** Typed outcome of {@link #addCert(PerasCert, long)}; peer data never throws. */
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

  private final Path dir;
  private final Path dataPath;
  private final PerasParams params;
  private final FileChannel lockChannel;
  private final FileLock lock;
  private FileChannel dataChannel;
  private final NavigableMap<PerasRoundNo, StoredCert> byRound = new TreeMap<>();
  private final List<DuplicateWinnerAlert> duplicateWinners = new ArrayList<>();
  private final AtomicLong duplicateWinnerCount = new AtomicLong();
  private StoredCert latestCertSeen; // retained across prunes (upstream status flips, cert stays)
  private boolean immTipKnown;
  private long immTipSlot;
  private volatile PerasWeightSnapshot weightSnapshot = PerasWeightSnapshot.EMPTY;
  private volatile Runnable onWeightSnapshotChanged;
  private boolean closed;

  private PerasCertStore(
      Path dir, PerasParams params, FileChannel lockChannel, FileLock lock, FileChannel ch) {
    this.dir = dir;
    this.dataPath = dir.resolve(DATA_FILE);
    this.params = params;
    this.lockChannel = lockChannel;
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
    FileChannel lockChannel = PerasWalSupport.openLockChannel(dir, LOCK_FILE);
    FileLock lock;
    try {
      lock = PerasWalSupport.acquireLock(lockChannel, dir.resolve(LOCK_FILE));
    } catch (IOException | RuntimeException e) {
      lockChannel.close();
      throw e;
    }
    Path dataPath = dir.resolve(DATA_FILE);
    boolean created = Files.notExists(dataPath);
    FileChannel dataChannel =
        FileChannel.open(
            dataPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    try {
      PerasCertStore store = new PerasCertStore(dir, params, lockChannel, lock, dataChannel);
      store.onWeightSnapshotChanged = onWeightSnapshotChanged;
      if (created) {
        PerasWalSupport.syncDir(dir);
      }
      PerasWalSupport.Scan scan = PerasWalSupport.scan(dataChannel, MAGIC);
      if (scan.lastGoodOffset() < dataChannel.size()) {
        dataChannel.truncate(scan.lastGoodOffset());
        dataChannel.force(true);
      }
      for (byte[] payload : scan.payloads()) {
        store.replay(payload);
      }
      store.recomputeSnapshotLocked();
      return store;
    } catch (IOException | RuntimeException e) {
      dataChannel.close();
      lock.close();
      lockChannel.close();
      throw e;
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
      long arrivalNanos = buf.getLong();
      byte[] certBytes = new byte[buf.remaining()];
      buf.get(certBytes);
      PerasCert cert = PerasCert.decode(certBytes);
      applyCertLocked(new StoredCert(cert, arrivalNanos), true);
    } else if (type == TYPE_PRUNE) {
      if (payload.length != 1 + 8) {
        throw new IOException("peras cert prune record malformed");
      }
      long slot = ByteBuffer.wrap(payload, 1, 8).getLong();
      applyPruneLocked(slot);
    } else {
      throw new IOException("peras cert log record type unknown: " + type);
    }
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("PerasCertStore is closed");
    }
  }

  private AddOutcome applyCertLocked(StoredCert stored, boolean replaying) {
    PerasRoundNo round = stored.roundNo();
    StoredCert existing = byRound.get(round);
    if (existing != null) {
      if (existing.cert().equals(stored.cert())) {
        return new AddOutcome(AddOutcome.Status.DUPLICATE_IDENTICAL, existing.cert(), false);
      }
      duplicateWinners.add(
          new DuplicateWinnerAlert(round, existing.cert(), stored.cert(), stored.arrivalNanos()));
      duplicateWinnerCount.incrementAndGet();
      return new AddOutcome(AddOutcome.Status.DUPLICATE_WINNER, existing.cert(), true);
    }
    byRound.put(round, stored);
    if (latestCertSeen == null || round.compareTo(latestCertSeen.roundNo()) > 0) {
      latestCertSeen = stored;
    }
    return new AddOutcome(AddOutcome.Status.ADDED, stored.cert(), false);
  }

  private void applyPruneLocked(long slot) {
    immTipKnown = true;
    immTipSlot = slot;
    byRound
        .values()
        .removeIf(
            stored -> {
              PerasBoostedBlock boosted = stored.cert().boostedBlock();
              if (boosted.isOrigin()) {
                return true; // Origin slot is below any settled slot (upstream GC parity)
              }
              return Long.compareUnsigned(boosted.point().orElseThrow().slot(), slot) < 0;
            });
    // latestCertSeen deliberately retained (point lookup for hasCertOnChain after GC).
  }

  private long boostWeight() {
    long w = params.weight().value();
    return w < 0 ? Long.MAX_VALUE : w; // saturating snapshot only accepts non-negative
  }

  private void recomputeSnapshotLocked() {
    PerasWeightSnapshot snapshot = PerasWeightSnapshot.EMPTY;
    long weight = boostWeight();
    for (StoredCert stored : byRound.values()) {
      snapshot = snapshot.addBoosted(stored.cert().boostedBlock(), weight);
    }
    if (immTipKnown) {
      snapshot = snapshot.pruneStrictlyBefore(immTipSlot);
    }
    publishSnapshotLocked(snapshot);
  }

  private void publishSnapshotLocked(PerasWeightSnapshot snapshot) {
    PerasWeightSnapshot previous = weightSnapshot;
    weightSnapshot = snapshot;
    if (previous.fingerprint() != snapshot.fingerprint()) {
      Runnable callback = onWeightSnapshotChanged;
      if (callback != null) {
        callback.run();
      }
    }
  }

  /** Install/replace the snapshot-change callback ({@code null} clears it). */
  public void setOnWeightSnapshotChanged(Runnable callback) {
    this.onWeightSnapshotChanged = callback;
  }

  /** Add {@code cert} with arrival {@code System.nanoTime()}. Peer duplicates never throw. */
  public AddOutcome addCert(PerasCert cert) throws IOException {
    return addCert(cert, System.nanoTime());
  }

  /**
   * Add a validated cert. Durable-first: the framed record is appended and fsynced before any
   * in-memory/weight-snapshot publication. A distinct second cert for a held round returns
   * {@link AddOutcome.Status#DUPLICATE_WINNER} and changes nothing else.
   */
  public synchronized AddOutcome addCert(PerasCert cert, long arrivalNanos) throws IOException {
    ensureOpen();
    Objects.requireNonNull(cert, "cert");
    StoredCert stored = new StoredCert(cert, arrivalNanos);
    AddOutcome outcome = applyCertLocked(stored, false);
    if (outcome.status() == AddOutcome.Status.ADDED) {
      byte[] certBytes = cert.encode();
      ByteBuffer payload = ByteBuffer.allocate(1 + 8 + certBytes.length);
      payload.put(TYPE_CERT);
      payload.putLong(arrivalNanos);
      payload.put(certBytes);
      // Write-ahead: if this throws, roll the in-memory index back to the pre-add state.
      try {
        PerasWalSupport.appendFramed(dataChannel, MAGIC, payload.array());
      } catch (IOException e) {
        byRound.remove(cert.roundNo());
        throw e;
      }
      recomputeSnapshotLocked();
    } else if (outcome.status() == AddOutcome.Status.DUPLICATE_WINNER) {
      // No durable write: canonical cert stands; the alert lives in memory (and is countable).
      // applyCertLocked already recorded it — nothing else to roll back.
    }
    return outcome;
  }

  /**
   * Prune every cert whose boosted slot is strictly below the settled {@code immTipSlot}
   * (callers MUST pass {@code ImmutableDb}'s settled tip slot, never an earlier one — length-based
   * {@code k=2160} immutability is preserved by construction). Durably logged before applying.
   */
  public synchronized void pruneStrictlyBefore(long immTipSlot) throws IOException {
    ensureOpen();
    ByteBuffer payload = ByteBuffer.allocate(1 + 8);
    payload.put(TYPE_PRUNE);
    payload.putLong(immTipSlot);
    PerasWalSupport.appendFramed(dataChannel, MAGIC, payload.array());
    applyPruneLocked(immTipSlot);
    recomputeSnapshotLocked();
  }

  /** The canonical cert for {@code roundNo}, if retained. */
  public synchronized Optional<StoredCert> cert(PerasRoundNo roundNo) {
    ensureOpen();
    Objects.requireNonNull(roundNo, "roundNo");
    return Optional.ofNullable(byRound.get(roundNo));
  }

  /** Rounds currently retained (the upstream {@code certIds} snapshot). */
  public synchronized Set<PerasRoundNo> certIds() {
    ensureOpen();
    return Set.copyOf(byRound.keySet());
  }

  /** Latest cert seen (max round), retained even after its point is pruned/GC'd. */
  public synchronized Optional<StoredCert> latestCertSeen() {
    ensureOpen();
    return Optional.ofNullable(latestCertSeen);
  }

  /** Recorded {@code MultipleWinnersInRound} alerts, in arrival order. */
  public synchronized List<DuplicateWinnerAlert> duplicateWinners() {
    ensureOpen();
    return List.copyOf(duplicateWinners);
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
  public synchronized int size() {
    ensureOpen();
    return byRound.size();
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
   * Corrected VR-1B on-chain check for the canonical cert of {@code roundNo} (falling back to the
   * retained latest-seen cert when {@code roundNo} was pruned): volatile points check {@code
   * volatileContains}; points at/below the settled tip check {@code immutableContains.test(slot,
   * hash)} — NEVER a vacuous accept from {@code slot < immTipSlot} alone. {@code Origin}-boosted
   * certs are on every chain.
   */
  public synchronized boolean hasCertOnChain(
      PerasRoundNo roundNo, PointContains volatileContains, PointContains immutableContains) {
    ensureOpen();
    Objects.requireNonNull(roundNo, "roundNo");
    Objects.requireNonNull(volatileContains, "volatileContains");
    Objects.requireNonNull(immutableContains, "immutableContains");
    PerasCert cert = null;
    StoredCert stored = byRound.get(roundNo);
    if (stored != null) {
      cert = stored.cert();
    } else if (latestCertSeen != null && latestCertSeen.roundNo().equals(roundNo)) {
      cert = latestCertSeen.cert();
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
      return immutableContains.test(point.slot(), hash);
    }
    return false;
  }

  @Override
  public synchronized void close() throws IOException {
    if (closed) {
      return;
    }
    closed = true;
    IOException failure = null;
    try {
      dataChannel.close();
    } catch (IOException e) {
      failure = e;
    }
    try {
      lock.release();
    } catch (IOException e) {
      if (failure == null) {
        failure = e;
      }
    }
    try {
      lockChannel.close();
    } catch (IOException e) {
      if (failure == null) {
        failure = e;
      }
    }
    if (failure != null) {
      throw failure;
    }
  }
}
