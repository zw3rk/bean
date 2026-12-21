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
import com.zw3rk.bean.crypto.Blake2b;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * unchanged. The retained alert detail and its dedup keys share one bounded FIFO map (keyed by
 * {@code (round, Blake2b-256(rejected cert))}, never the full rejected cert), so both stay
 * strictly {@code <= }{@value #MAX_RETAINED_DUPLICATE_ALERTS} entries. Canonical certs pruned
 * below the settled tip are summarised (digest + boosted block + arrival, never the full cert)
 * in a bounded pruned-summary window behind a monotonic durable {@code prunedFloorRound}
 * watermark, so a pruned round can never be split-brained by a conflicting later winner while
 * heap and compacted disk stay O(volatile window) forever.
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

  /** Maximum retained lightweight summaries of pruned canonical certs (full certs are dropped). */
  static final int MAX_RETAINED_PRUNED_SUMMARIES = 256;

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

  /**
   * Alert recorded (never thrown) when a second distinct cert arrives for a held round. {@code
   * canonical} is the retained canonical cert, or {@code null} when the canonical cert was
   * already pruned to a {@link PrunedCertSummary} within the retained summary window (only its
   * digest survives, so the conflict is detected by digest, not by the full cert).
   */
  public record DuplicateWinnerAlert(
      PerasRoundNo roundNo, PerasCert canonical, PerasCert rejected, long arrivalRelativeNanos) {}

  /**
   * Typed outcome of {@link #addCert(PerasCert, long)}; peer duplicates never throw. {@code
   * canonicalCert} is non-null except when (a) {@code DUPLICATE_WINNER} against a canonical cert
   * retained only as a pruned summary <em>within</em> the retained summary window (only its
   * digest survives, so {@code null}), or (b) {@code PRUNED_HISTORICAL} for a round at or below
   * the pruned floor, <em>beyond</em> the retained summary window (only the floor watermark
   * survives, so {@code null}).
   */
  public record AddOutcome(
      Status status, PerasCert canonicalCert, boolean multipleWinnersInRound, boolean newlyRecorded) {
    /** Compatibility form: {@code newlyRecorded=false} (preview/non-mutating outcomes). */
    public AddOutcome(Status status, PerasCert canonicalCert, boolean multipleWinnersInRound) {
      this(status, canonicalCert, multipleWinnersInRound, false);
    }

    public enum Status {
      ADDED,
      DUPLICATE_IDENTICAL,
      /** A second distinct cert for this round: alert recorded, canonical cert kept. */
      DUPLICATE_WINNER,
      /**
       * The round is at or below the durable pruned floor (already settled and summarised out):
       * rejected cleanly with no mutation of the live index or {@code latestCertSeen}.
       */
      PRUNED_HISTORICAL
    }

    public AddOutcome {
      Objects.requireNonNull(status, "status");
    }
  }

  /**
   * Lightweight summary of a pruned canonical cert: Blake2b-256 of its CBOR encoding, its
   * boosted block (sufficient for {@code hasCertOnChain}) and its durable arrival time. The full
   * {@link PerasCert} is deliberately NOT retained (~100 bytes, not ~30 KB).
   */
  record PrunedCertSummary(byte[] certDigest32, PerasBoostedBlock boostedBlock, long arrivalRelativeNanos) {
    PrunedCertSummary {
      Objects.requireNonNull(certDigest32, "certDigest32");
      if (certDigest32.length != 32) {
        throw new IllegalArgumentException("certDigest32 must be exactly 32 bytes");
      }
      certDigest32 = certDigest32.clone();
      Objects.requireNonNull(boostedBlock, "boostedBlock");
    }

    @Override
    public byte[] certDigest32() {
      return certDigest32.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof PrunedCertSummary that
          && Arrays.equals(certDigest32, that.certDigest32)
          && boostedBlock.equals(that.boostedBlock)
          && arrivalRelativeNanos == that.arrivalRelativeNanos;
    }

    @Override
    public int hashCode() {
      return 31 * (31 * Arrays.hashCode(certDigest32) + boostedBlock.hashCode())
          + Long.hashCode(arrivalRelativeNanos);
    }
  }

  /** Dedup key for duplicate-winner alerts: round plus a 32-byte cert digest (never hex CBOR). */
  private record AlertKey(PerasRoundNo round, byte[] certDigest32) {
    AlertKey {
      Objects.requireNonNull(round, "round");
      Objects.requireNonNull(certDigest32, "certDigest32");
      if (certDigest32.length != 32) {
        throw new IllegalArgumentException("certDigest32 must be exactly 32 bytes");
      }
      certDigest32 = certDigest32.clone();
    }

    @Override
    public byte[] certDigest32() {
      return certDigest32.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof AlertKey that
          && round.equals(that.round)
          && Arrays.equals(certDigest32, that.certDigest32);
    }

    @Override
    public int hashCode() {
      return 31 * round.hashCode() + Arrays.hashCode(certDigest32);
    }
  }

  static final String DATA_FILE = "peras-certs.dat";
  static final String LOCK_FILE = "peras-cert-store.lock";
  private static final int MAGIC = 0x50435254; // "PCRT"
  private static final byte TYPE_CERT = 1;
  private static final byte TYPE_PRUNE = 2;
  private static final byte TYPE_PRUNED_FLOOR = 3;
  private static final byte TYPE_PRUNED_SUMMARY = 4;
  private static final byte TYPE_LATEST = 5;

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
  /**
   * ObjectDiffusion ticket index (Wave P4): maps each monotonic arrival ticket to the round of
   * the canonical cert that received it, for certs currently in {@link #byRound}. Tickets are
   * assigned in admission order (replay order after a restart, so the cursor is stable), start
   * at 1 (ticket 0 is the upstream zero ticket, before the first object), and are dropped when
   * their cert is pruned. Guarded by {@code stateLock}.
   */
  private final NavigableMap<Long, PerasRoundNo> ticketToRound = new TreeMap<>();
  private long lastTicketNo; // guarded by stateLock
  /**
   * Bounded summaries of pruned canonical certs (full certs dropped), keyed by round in unsigned
   * order so overflow evicts the minimum round — never the oldest-inserted (e.g. an {@code
   * Origin} cert for a high round), which would poison {@link #prunedFloorRound} past live
   * rounds. Invariant: every retained round is {@code > prunedFloorRound}.
   */
  private final NavigableMap<PerasRoundNo, PrunedCertSummary> prunedSummaries = new TreeMap<>();
  /** Monotonic (unsigned) watermark covering every round evicted from {@link #prunedSummaries}. */
  private PerasRoundNo prunedFloorRound; // guarded by stateLock; null = unset
  /** Bounded FIFO alert detail + dedup keys in one map: both stay {@code <=} the cap together. */
  private final LinkedHashMap<AlertKey, DuplicateWinnerAlert> duplicateAlerts = new LinkedHashMap<>();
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
    FileChannel dataChannel = null;
    try {
      // Inside the try: an IOException here must not leak lock/lockChannel or strand the
      // HELD_LOCK_PATHS registration for the life of the JVM.
      dataChannel =
          FileChannel.open(
              dataPath,
              StandardOpenOption.CREATE,
              StandardOpenOption.READ,
              StandardOpenOption.WRITE);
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
    if (resource == null) {
      return;
    }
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
    if (type == TYPE_CERT || type == TYPE_LATEST) {
      StoredCert stored = decodeStoredCert(payload);
      synchronized (stateLock) {
        if (type == TYPE_LATEST) {
          // Compacted latest-seen cert pruned out of byRound: restore it directly (the
          // summary/floor guards in checkAddLocked must not reject its own latest cert).
          if (latestCertSeen == null
              || stored.roundNo().compareTo(latestCertSeen.roundNo()) > 0) {
            latestCertSeen = stored;
          }
        } else {
          applyCertLocked(stored);
        }
      }
    } else if (type == TYPE_PRUNED_FLOOR) {
      if (payload.length != 1 + 8) {
        throw new IOException("peras cert pruned-floor record malformed");
      }
      PerasRoundNo floor = new PerasRoundNo(ByteBuffer.wrap(payload, 1, 8).getLong());
      synchronized (stateLock) {
        advancePrunedFloorLocked(floor);
      }
    } else if (type == TYPE_PRUNED_SUMMARY) {
      // type(1) + round(8) + arrival(8) + digest(32) + boostedLen(4) + boosted CBOR
      if (payload.length < 1 + 8 + 8 + 32 + 4 + 1) {
        throw new IOException("peras cert pruned-summary record too short");
      }
      ByteBuffer buf = ByteBuffer.wrap(payload, 1, payload.length - 1);
      PerasRoundNo round = new PerasRoundNo(buf.getLong());
      long arrival = buf.getLong();
      byte[] digest = new byte[32];
      buf.get(digest);
      int boostedLen = buf.getInt();
      if (boostedLen <= 0 || boostedLen != buf.remaining()) {
        throw new IOException("peras cert pruned-summary boosted block malformed");
      }
      byte[] boostedBytes = new byte[boostedLen];
      buf.get(boostedBytes);
      PerasBoostedBlock boosted;
      try {
        boosted = PerasBoostedBlock.decode(boostedBytes);
      } catch (RuntimeException undecodable) {
        throw new IOException("peras cert pruned-summary record undecodable", undecodable);
      }
      synchronized (stateLock) {
        recordPrunedSummaryLocked(round, new PrunedCertSummary(digest, boosted, arrival));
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

  private static StoredCert decodeStoredCert(byte[] payload) throws IOException {
    if (payload.length < 1 + 8 + 1) {
      throw new IOException("peras cert record too short");
    }
    ByteBuffer buf = ByteBuffer.wrap(payload, 1, payload.length - 1);
    long arrivalRelativeNanos = buf.getLong();
    byte[] certBytes = new byte[buf.remaining()];
    buf.get(certBytes);
    try {
      return new StoredCert(PerasCert.decode(certBytes), arrivalRelativeNanos);
    } catch (RuntimeException undecodable) {
      throw new IOException("peras cert log record undecodable", undecodable);
    }
  }

  private void advancePrunedFloorLocked(PerasRoundNo floor) {
    if (prunedFloorRound == null || floor.compareTo(prunedFloorRound) > 0) {
      prunedFloorRound = floor;
      // Preserve ∀ r ∈ prunedSummaries : r > prunedFloorRound unconditionally — including WAL
      // replay where a TYPE_PRUNED_FLOOR record may arrive after older summaries.
      prunedSummaries.headMap(prunedFloorRound, true).clear();
    }
  }

  /**
   * Record a pruned summary, evicting the minimum round on overflow and advancing the floor to
   * that evicted (minimum) round. Insert-first then evict-min ensures an out-of-order/{@code
   * Origin} summary for a high round can never ratchet the floor past still-live lower rounds:
   * the floor only ever covers the smallest evicted round, and rounds already at/below the floor
   * need no summary (the floor itself refuses them as {@code PRUNED_HISTORICAL}).
   */
  private void recordPrunedSummaryLocked(PerasRoundNo round, PrunedCertSummary summary) {
    if (prunedFloorRound != null && round.compareTo(prunedFloorRound) <= 0) {
      return; // already covered by the monotonic floor
    }
    if (prunedSummaries.containsKey(round)) {
      return; // canonical already anchored for this round
    }
    prunedSummaries.put(round, summary);
    while (prunedSummaries.size() > MAX_RETAINED_PRUNED_SUMMARIES) {
      PerasRoundNo smallest = prunedSummaries.pollFirstEntry().getKey();
      advancePrunedFloorLocked(smallest);
    }
  }

  private static PrunedCertSummary summaryOf(StoredCert stored) {
    return new PrunedCertSummary(
        Blake2b.hash256(stored.cert().encode()),
        stored.cert().boostedBlock(),
        stored.arrivalRelativeNanos());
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
    if (canonical == null
        && latestCertSeen != null
        && latestCertSeen.roundNo().equals(round)) {
      canonical = latestCertSeen;
    }
    if (canonical != null) {
      if (canonical.cert().equals(stored.cert())) {
        return new AddOutcome(AddOutcome.Status.DUPLICATE_IDENTICAL, canonical.cert(), false);
      }
      return new AddOutcome(AddOutcome.Status.DUPLICATE_WINNER, canonical.cert(), true);
    }
    PrunedCertSummary summary = prunedSummaries.get(round);
    if (summary != null) {
      byte[] digest = Blake2b.hash256(stored.cert().encode());
      if (Arrays.equals(digest, summary.certDigest32())) {
        // Digest equality implies encoding equality: the incoming cert IS the canonical cert.
        return new AddOutcome(AddOutcome.Status.DUPLICATE_IDENTICAL, stored.cert(), false);
      }
      // Full canonical cert was dropped at prune time; only its digest survives (canonical null).
      return new AddOutcome(AddOutcome.Status.DUPLICATE_WINNER, null, true);
    }
    if (prunedFloorRound != null && round.compareTo(prunedFloorRound) <= 0) {
      return new AddOutcome(AddOutcome.Status.PRUNED_HISTORICAL, null, false);
    }
    return null;
  }

  /**
   * Record a duplicate-winner alert in the single bounded FIFO map: dedup key and retained
   * detail are evicted together, so both stay {@code <= }{@value #MAX_RETAINED_DUPLICATE_ALERTS}
   * entries regardless of live vs. pruned rounds. {@code canonical} may be null when it was
   * pruned to a summary (see {@link PrunedCertSummary}).
   */
  /** @return {@code true} iff this call newly recorded (and counted) the alert (NEW LOW-2). */
  private boolean recordDuplicateWinnerLocked(PerasCert canonical, StoredCert rejected) {
    AlertKey key =
        new AlertKey(rejected.roundNo(), Blake2b.hash256(rejected.cert().encode()));
    if (duplicateAlerts.containsKey(key)) {
      return false; // exact replay of a known conflict: counted once, retained once
    }
    duplicateWinnerCount.incrementAndGet();
    if (duplicateAlerts.size() >= MAX_RETAINED_DUPLICATE_ALERTS) {
      Iterator<AlertKey> eldest = duplicateAlerts.keySet().iterator();
      eldest.next();
      eldest.remove();
    }
    duplicateAlerts.put(
        key,
        new DuplicateWinnerAlert(
            rejected.roundNo(), canonical, rejected.cert(), rejected.arrivalRelativeNanos()));
    return true;
  }

  /**
   * Insert a known-new cert. Already-settled certs (boosted slot below the settled tip) are
   * summarised in the bounded pruned-summary window instead of {@code byRound} so their round
   * can never be split-brained. Returns whether the cert entered {@code byRound} (snapshot may
   * change).
   */
  private boolean applyNewCertLocked(StoredCert stored) {
    PerasRoundNo round = stored.roundNo();
    if (latestCertSeen == null || round.compareTo(latestCertSeen.roundNo()) > 0) {
      latestCertSeen = stored;
    }
    if (isSettledBelowImmTip(stored.cert())) {
      recordPrunedSummaryLocked(round, summaryOf(stored));
      return false;
    }
    byRound.put(round, stored);
    long ticket = ++lastTicketNo;
    ticketToRound.put(ticket, round);
    stateLock.notifyAll(); // release awaitCertsAfter waiters (guarded by stateLock)
    return true;
  }

  /** Replay-time apply: full check + insert/alert, no persistence. Caller holds lock. */
  private AddOutcome applyCertLocked(StoredCert stored) {
    AddOutcome preview = checkAddLocked(stored);
    if (preview != null) {
      if (preview.status() == AddOutcome.Status.DUPLICATE_WINNER) {
        boolean newly = recordDuplicateWinnerLocked(preview.canonicalCert(), stored);
        return new AddOutcome(
            preview.status(), preview.canonicalCert(), preview.multipleWinnersInRound(), newly);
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
    immTipSlot = slot; // publish data before the flag: unsynchronized readers never see stale 0
    immTipKnown = true;
    Iterator<Map.Entry<PerasRoundNo, StoredCert>> it = byRound.entrySet().iterator();
    java.util.Set<PerasRoundNo> prunedRounds = new java.util.HashSet<>();
    while (it.hasNext()) {
      var entry = it.next();
      if (isSettledBelowSlot(entry.getValue().cert(), slot)) {
        recordPrunedSummaryLocked(entry.getKey(), summaryOf(entry.getValue()));
        prunedRounds.add(entry.getKey());
        it.remove();
      }
    }
    // L-3: single-pass ticket eviction for the whole pruned batch (was O(P*N) per round).
    if (!prunedRounds.isEmpty()) {
      ticketToRound.values().removeIf(prunedRounds::contains);
    }
    // Duplicate-winner alerts age out of their bounded FIFO on their own; latestCertSeen is
    // deliberately retained (point lookup for hasCertOnChain after GC).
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
          boolean newly = recordDuplicateWinnerLocked(preview.canonicalCert(), stored);
          outcome =
              new AddOutcome(
                  preview.status(),
                  preview.canonicalCert(),
                  preview.multipleWinnersInRound(),
                  newly);
        } else {
          outcome = preview;
        }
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
   * are summarised in the bounded pruned-summary window (full certs dropped).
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
   * Atomically rewrite the log holding ONLY durable state going forward: surviving {@code
   * byRound} certs, the {@code latestCertSeen} cert when it is not among them, the pruned-floor
   * watermark (if any), the bounded pruned summaries, and the {@code PRUNE} record for the
   * settled tip (if known) — historical full {@link PerasCert}s beyond that window are dropped,
   * never rewritten. Replaying this order (survivors/latest first, floor/summaries next, prune
   * last so no survivor is re-pruned) reconstructs {@code immTipSlot}, {@code latestCertSeen},
   * the floor, the summaries and the snapshot exactly. Temp file + {@code force(true)} + {@code
   * ATOMIC_MOVE} (fail-closed, no non-atomic fallback) + parent-directory fsync; in-memory state
   * is unchanged by a successful rewrite.
   */
  public void compact() throws IOException {
    synchronized (stateLock) {
      ensureOpenLocked();
      ensureNotTaintedLocked();
      List<StoredCert> survivors = new ArrayList<>(byRound.values());
      StoredCert latest = latestCertSeen;
      PerasRoundNo floor = prunedFloorRound;
      List<Map.Entry<PerasRoundNo, PrunedCertSummary>> summaries =
          new ArrayList<>(prunedSummaries.entrySet());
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
          for (StoredCert stored : survivors) {
            pos = writeCertPayload(tmpChannel, pos, stored);
          }
          if (latest != null && !byRound.containsKey(latest.roundNo())) {
            pos = writeFramed(tmpChannel, pos, certPayload(TYPE_LATEST, latest));
          }
          if (floor != null) {
            ByteBuffer payload = ByteBuffer.allocate(1 + 8);
            payload.put(TYPE_PRUNED_FLOOR);
            payload.putLong(floor.value());
            pos = writeFramed(tmpChannel, pos, payload.array());
          }
          for (Map.Entry<PerasRoundNo, PrunedCertSummary> entry : summaries) {
            pos = writeFramed(tmpChannel, pos, summaryPayload(entry.getKey(), entry.getValue()));
          }
          if (known) {
            ByteBuffer payload = ByteBuffer.allocate(1 + 8);
            payload.put(TYPE_PRUNE);
            payload.putLong(slot);
            pos = writeFramed(tmpChannel, pos, payload.array());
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
    return writeFramed(channel, pos, certPayload(TYPE_CERT, stored));
  }

  private static byte[] certPayload(byte type, StoredCert stored) {
    byte[] certBytes = stored.cert().encode();
    ByteBuffer payload = ByteBuffer.allocate(1 + 8 + certBytes.length);
    payload.put(type);
    payload.putLong(stored.arrivalRelativeNanos());
    payload.put(certBytes);
    return payload.array();
  }

  private static byte[] summaryPayload(PerasRoundNo round, PrunedCertSummary summary) {
    byte[] boostedBytes = summary.boostedBlock().encode();
    ByteBuffer payload =
        ByteBuffer.allocate(1 + 8 + 8 + 32 + 4 + boostedBytes.length);
    payload.put(TYPE_PRUNED_SUMMARY);
    payload.putLong(round.value());
    payload.putLong(summary.arrivalRelativeNanos());
    payload.put(summary.certDigest32());
    payload.putInt(boostedBytes.length);
    payload.put(boostedBytes);
    return payload.array();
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

  /**
   * Atomic inclusion view (M-3): {@code (latestCertSeen, knownRoundIds)} read under ONE {@code
   * stateLock} acquisition. {@code knownRoundIds} is the full round knowledge for {@link
   * PerasCertInclusion#noCertsFromTwoRoundsAgo}: live rounds UNION pruned summaries UNION the
   * latest-seen round — so an Origin round-0 cert pruned from the live index on a small-k
   * devnet (its summary retained) never spuriously trips {@code noCertsFromTwoRoundsAgo} at
   * round 2 during steady state.
   */
  public record InclusionView(Optional<StoredCert> latestCertSeen, Set<PerasRoundNo> knownRoundIds) {
    public InclusionView {
      Objects.requireNonNull(latestCertSeen, "latestCertSeen");
      knownRoundIds = Set.copyOf(Objects.requireNonNull(knownRoundIds, "knownRoundIds"));
    }
  }

  /** The atomic {@link InclusionView} under one lock (M-3). */
  public InclusionView inclusionView() {
    synchronized (stateLock) {
      ensureOpenLocked();
      Set<PerasRoundNo> known = new java.util.HashSet<>(byRound.keySet());
      known.addAll(prunedSummaries.keySet());
      if (latestCertSeen != null) {
        known.add(latestCertSeen.roundNo());
      }
      if (prunedFloorRound != null) {
        // Every round at/below the evicted-summary floor is known-pruned history: represent
        // it by the floor round itself is wrong for arbitrary curr-2, so instead expand is
        // impossible — callers needing exact curr-2 membership for ancient rounds consult
        // hasCert semantics; the floor only ever covers rounds far behind any live curr-2.
        known.add(prunedFloorRound);
      }
      return new InclusionView(Optional.ofNullable(latestCertSeen), known);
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
      return List.copyOf(duplicateAlerts.values());
    }
  }

  /** Retained dedup keys (package-visible diagnostics): always equals the retained alert count. */
  int retainedDuplicateAlertKeys() {
    synchronized (stateLock) {
      return duplicateAlerts.size();
    }
  }

  /** Retained pruned-cert summaries (package-visible diagnostics/tests); strictly bounded. */
  int retainedPrunedSummaryCount() {
    synchronized (stateLock) {
      return prunedSummaries.size();
    }
  }

  /** Durable pruned floor watermark, if any summary was ever evicted (diagnostics/tests). */
  Optional<PerasRoundNo> prunedFloorRound() {
    synchronized (stateLock) {
      return Optional.ofNullable(prunedFloorRound);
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
   * the retained latest-seen cert, then the pruned summary's boosted block): volatile points
   * check {@code volatileContains}; points at/below the settled tip check {@code
   * immutableContains.test(slot, hash)} — NEVER a vacuous accept from {@code slot < immTipSlot}
   * alone. {@code Origin}-boosted certs are on every chain. The external predicates are invoked
   * strictly OUTSIDE {@code stateLock} (only the boosted block + tip snapshot is taken under it),
   * so no {@code stateLock <-> ChainDB} lock inversion can arise.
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
    PerasBoostedBlock boosted;
    boolean tipKnown;
    long tipSlot;
    synchronized (stateLock) {
      ensureOpenLocked();
      StoredCert stored = byRound.get(roundNo);
      if (stored == null
          && latestCertSeen != null
          && latestCertSeen.roundNo().equals(roundNo)) {
        stored = latestCertSeen;
      }
      if (stored != null) {
        boosted = stored.cert().boostedBlock();
      } else {
        PrunedCertSummary summary = prunedSummaries.get(roundNo);
        boosted = summary == null ? null : summary.boostedBlock();
      }
      tipKnown = immTipKnown;
      tipSlot = immTipSlot;
    }
    // External predicates strictly OUTSIDE stateLock: snapshot above is the only shared state.
    if (boosted == null) {
      return false;
    }
    if (boosted.isOrigin()) {
      return true;
    }
    PerasBoostedBlock.Point point = boosted.point().orElseThrow();
    byte[] hash = point.hash();
    if (volatileContains.test(point.slot(), hash)) {
      return true;
    }
    if (tipKnown && Long.compareUnsigned(point.slot(), tipSlot) <= 0) {
      return Long.compareUnsigned(point.slot(), candidateSlot) <= 0
          && immutableContains.test(point.slot(), hash);
    }
    return false;
  }

  // ---- ObjectDiffusion ticket cursor (Wave P4) -----------------------------------------------------

  /**
   * The highest ticket assigned so far (0 = none yet, upstream's zero ticket): pass the result
   * of a previous call (or the cursor of an outbound session) to {@link #getCertsAfter}.
   */
  public long nextTicket() {
    synchronized (stateLock) {
      ensureOpenLocked();
      return lastTicketNo;
    }
  }

  /**
   * Non-blocking ticket read (upstream {@code getCertsAfter} / {@code oprObjectsAfter}): up to
   * {@code max} canonical certs with ticket strictly greater than {@code ticket}, keyed by
   * ticket in ascending order. Pruned certs are absent (their tickets were dropped at prune
   * time); a cursor behind the prune front simply resumes at the first surviving ticket.
   */
  public java.util.NavigableMap<Long, StoredCert> getCertsAfter(long ticket, int max) {
    synchronized (stateLock) {
      ensureOpenLocked();
      return getCertsAfterLocked(ticket, max);
    }
  }

  private java.util.NavigableMap<Long, StoredCert> getCertsAfterLocked(long ticket, int max) {
    java.util.NavigableMap<Long, StoredCert> out = new TreeMap<>();
    if (max <= 0) {
      return out;
    }
    for (Map.Entry<Long, PerasRoundNo> entry : ticketToRound.tailMap(ticket, false).entrySet()) {
      StoredCert stored = byRound.get(entry.getValue());
      if (stored != null) {
        out.put(entry.getKey(), stored);
        if (out.size() >= max) {
          break;
        }
      }
    }
    return out;
  }

  /**
   * Blocking ticket read (upstream outbound STM {@code retry}): wait until at least one cert
   * after {@code ticket} exists, then return up to {@code max} of them. Returns empty only when
   * the store is closed while waiting. Interruptible.
   */
  public java.util.NavigableMap<Long, StoredCert> awaitCertsAfter(long ticket, int max)
      throws InterruptedException {
    if (max <= 0) {
      return new TreeMap<>(); // L-3: never park for a zero-size read
    }
    synchronized (stateLock) {
      // C-3: no ensureOpenLocked() here — a waiter woken by close() (or a fresh call after
      // close) returns what is ready (empty when nothing is) instead of throwing
      // IllegalStateException into the outbound driver.
      while (true) {
        java.util.NavigableMap<Long, StoredCert> ready = getCertsAfterLocked(ticket, max);
        if (!ready.isEmpty() || closed) {
          return ready;
        }
        stateLock.wait();
      }
    }
  }

  /** Whether {@link #close()} has run (outbound/inbound drivers exit cleanly on it, M-2/C-3). */
  public boolean isClosed() {
    synchronized (stateLock) {
      return closed;
    }
  }

  /**
   * Whether {@code roundNo} is already known (M-6): retained in {@code byRound}, the latest
   * cert seen, a retained pruned summary, or at/below the durable pruned floor.
   */
  public boolean hasKnownRound(PerasRoundNo roundNo) {
    Objects.requireNonNull(roundNo, "roundNo");
    synchronized (stateLock) {
      ensureOpenLocked();
      if (byRound.containsKey(roundNo)) {
        return true;
      }
      if (latestCertSeen != null && latestCertSeen.roundNo().equals(roundNo)) {
        return true;
      }
      if (prunedSummaries.containsKey(roundNo)) {
        return true;
      }
      return prunedFloorRound != null && roundNo.compareTo(prunedFloorRound) <= 0;
    }
  }

  /**
   * Read-only admission preview (Wave P4 pre-crypto dedup): the {@link AddOutcome} {@link
   * #addCert} would return for {@code cert}, without mutating anything — {@code ADDED} when the
   * cert is new, {@code DUPLICATE_IDENTICAL}/{@code DUPLICATE_WINNER}/{@code PRUNED_HISTORICAL}
   * otherwise (arrival time is irrelevant to the check and not recorded).
   */
  public AddOutcome previewAddCert(PerasCert cert) {
    Objects.requireNonNull(cert, "cert");
    synchronized (stateLock) {
      ensureOpenLocked();
      // M-3: a replay of an already-recorded conflict (round, digest) is a known duplicate —
      // refuse it pre-crypto as DUPLICATE_IDENTICAL instead of re-verifying/re-counting. The
      // mutating addCert path keeps DUPLICATE_WINNER semantics (store tests pin that).
      // NEW LOW-1: only encode+hash when there ARE recorded alerts to dedup against — the
      // 99.999% normal path (no alerts yet) does zero throwaway CBOR under stateLock.
      if (!duplicateAlerts.isEmpty()) {
        AlertKey alertKey = new AlertKey(cert.roundNo(), Blake2b.hash256(cert.encode()));
        DuplicateWinnerAlert known = duplicateAlerts.get(alertKey);
        if (known != null) {
          return new AddOutcome(AddOutcome.Status.DUPLICATE_IDENTICAL, known.canonical(), false);
        }
      }
      AddOutcome preview = checkAddLocked(new StoredCert(cert, 0L));
      return preview != null ? preview : new AddOutcome(AddOutcome.Status.ADDED, cert, false);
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
      stateLock.notifyAll(); // release awaitCertsAfter waiters so they observe the close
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
