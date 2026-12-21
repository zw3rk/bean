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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Crash-safe anti-equivocation WAL for this node's own Peras votes, keyed by {@code (roundNo,
 * poolId)} — never by seat index alone, because committee seat indices can shift across an
 * epoch-boundary reorg while the pool identity (28-byte {@code poolId}) does not.
 *
 * <p><b>Durability order (strict):</b> check the in-memory index → append the framed CRC32C
 * record → {@code channel.force(true)} (plus parent-directory fsync on file creation/rotation)
 * → only then publish into memory and return the durable receipt. A {@code kill -9} therefore
 * cannot leave a diffused vote that carries no durable record. Re-recording the identical vote
 * is idempotent (safe re-diffusion after restart); recording a <em>different</em> vote for the
 * same {@code (roundNo, poolId)} throws {@link EquivocationPreventedException} and writes
 * nothing.
 *
 * <p><b>Single writer.</b> Opening acquires an exclusive {@link java.nio.channels.FileLock} on
 * {@code <dir>/peras-own-vote.lock} and fails closed if another process holds it. Caveat: this
 * lock cannot stop an HA active-active deployment where two processes on different hosts share
 * one BLS key and one filesystem view that does not honour POSIX locks — such a deployment must
 * run a single active voter or an external fencing mechanism; the WAL guarantees anti-
 * equivocation only within one lock domain.
 *
 * <p><b>Recovery.</b> Opening scans the log, verifies every CRC32C, truncates only a strictly
 * final torn tail (a mid-write crash), and fails closed with {@link IOException} — without
 * truncating — on mid-file corruption. It reloads all retained own votes, so a restarted voter re-diffuses
 * active-round votes via {@link #activeOwnVotes(PerasRoundNo)} instead of silently withholding
 * (which could itself force a cooldown) — and can never sign a conflicting second vote.
 *
 * <p><b>Compaction.</b> {@link #compact(PerasRoundNo)} atomically rewrites survivors
 * ({@code round >= minRetainedRound}) through a temp file + {@code force(true)} + {@code
 * ATOMIC_MOVE} + parent-directory fsync, persisting a monotonic {@code compactedFloorRound}
 * watermark at the head of the rewritten log; {@link #recordOwnVote} refuses any vote below
 * that floor with {@link EquivocationPreventedException}.
 */
public final class PerasOwnVoteWal implements AutoCloseable {

  /** Refusal to sign/record a second, different vote for the same {@code (roundNo, poolId)}. */
  public static final class EquivocationPreventedException extends RuntimeException {
    public EquivocationPreventedException(String message) {
      super(message);
    }
  }

  /** Fail-closed single-writer lock contention (another process/JVM holds the WAL). */
  public static final class SingleWriterLockException extends IllegalStateException {
    public SingleWriterLockException(String message) {
      super(message);
    }

    public SingleWriterLockException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** One durable own vote: the durable receipt returned by {@link #recordOwnVote}. */
  public record StoredOwnVote(PerasRoundNo roundNo, byte[] poolId, PerasVote vote) {

    public StoredOwnVote {
      Objects.requireNonNull(roundNo, "roundNo");
      poolId = requirePoolId(poolId);
      Objects.requireNonNull(vote, "vote");
      if (!vote.roundNo().equals(roundNo)) {
        throw new IllegalArgumentException(
            "vote round " + vote.roundNo().unsignedValue() + " != key round "
                + roundNo.unsignedValue());
      }
    }

    @Override
    public byte[] poolId() {
      return poolId.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof StoredOwnVote that
          && roundNo.equals(that.roundNo)
          && Arrays.equals(poolId, that.poolId)
          && vote.equals(that.vote);
    }

    @Override
    public int hashCode() {
      int result = Objects.hash(roundNo, vote);
      result = 31 * result + Arrays.hashCode(poolId);
      return result;
    }
  }

  private record Key(PerasRoundNo roundNo, String poolIdHex) {}

  static final String DATA_FILE = "peras-own-votes.dat";
  static final String LOCK_FILE = "peras-own-vote.lock";
  private static final int MAGIC = 0x504F5657; // "POVW"
  private static final int POOL_ID_LEN = 28;

  private static final byte TYPE_WATERMARK = (byte) 0xFE;

  private final Path dir;
  private final Path dataPath;
  private final FileChannel lockChannel;
  private final Path lockCanonicalPath;
  private final FileLock lock;
  private FileChannel dataChannel;
  private final Map<Key, StoredOwnVote> byKey = new LinkedHashMap<>();
  private final AtomicBoolean tainted = new AtomicBoolean();
  private PerasRoundNo compactedFloorRound = PerasRoundNo.ZERO;
  private boolean closed;

  private PerasOwnVoteWal(
      Path dir,
      FileChannel lockChannel,
      Path lockCanonicalPath,
      FileLock lock,
      FileChannel dataChannel) {
    this.dir = dir;
    this.dataPath = dir.resolve(DATA_FILE);
    this.lockChannel = lockChannel;
    this.lockCanonicalPath = lockCanonicalPath;
    this.lock = lock;
    this.dataChannel = dataChannel;
  }

  static byte[] requirePoolId(byte[] poolId) {
    Objects.requireNonNull(poolId, "poolId");
    if (poolId.length != POOL_ID_LEN) {
      throw new IllegalArgumentException(
          "poolId must be exactly " + POOL_ID_LEN + " bytes, got " + poolId.length);
    }
    return poolId.clone();
  }

  private static String hex(byte[] bytes) {
    StringBuilder sb = new StringBuilder(bytes.length * 2);
    for (byte b : bytes) {
      sb.append(Character.forDigit((b >> 4) & 0xF, 16));
      sb.append(Character.forDigit(b & 0xF, 16));
    }
    return sb.toString();
  }

  /** Open (creating if needed) the WAL in {@code dir}, recovering committed votes. */
  public static PerasOwnVoteWal open(Path dir) throws IOException {
    Objects.requireNonNull(dir, "dir");
    Files.createDirectories(dir);
    PerasWalSupport.LockRegistration registration = PerasWalSupport.openLockChannel(dir, LOCK_FILE);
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
      PerasOwnVoteWal wal =
          new PerasOwnVoteWal(dir, lockChannel, registration.canonicalPath(), lock, dataChannel);
      // Unconditional once on open: fsyncs a directory entry a prior crash may have left unsynced.
      PerasWalSupport.syncDir(dir);
      PerasWalSupport.Scan scan = PerasWalSupport.scan(dataChannel, MAGIC);
      if (scan.lastGoodOffset() < dataChannel.size()) {
        dataChannel.truncate(scan.lastGoodOffset());
        dataChannel.force(true);
      }
      for (byte[] payload : scan.payloads()) {
        if (isWatermarkPayload(payload)) {
          wal.compactedFloorRound =
              maxUnsigned(wal.compactedFloorRound, new PerasRoundNo(decodeWatermark(payload)));
          continue;
        }
        StoredOwnVote stored;
        try {
          stored = decodePayload(payload);
        } catch (RuntimeException malformed) {
          // A CRC-valid payload this build cannot decode (e.g. a future format) must not be
          // silently dropped into equivocation risk: fail closed at open.
          throw new IOException("peras own-vote WAL record undecodable", malformed);
        }
        StoredOwnVote prev = wal.byKey.putIfAbsent(new Key(stored.roundNo(), hex(stored.poolId())), stored);
        if (prev != null && !prev.vote().equals(stored.vote())) {
          throw new IOException(
              "peras own-vote WAL contains conflicting duplicate records for (round="
                  + stored.roundNo().unsignedValue()
                  + ", poolId=" + hex(stored.poolId()) + "); refusing to open");
        }
      }
      return wal;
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

  private static PerasRoundNo maxUnsigned(PerasRoundNo a, PerasRoundNo b) {
    return a.compareTo(b) >= 0 ? a : b;
  }

  private static boolean isWatermarkPayload(byte[] payload) {
    // Vote payloads are at least 8+1+28+voteBytes long; a 9-byte payload headed by
    // TYPE_WATERMARK is unambiguously the compaction-floor watermark frame.
    return payload.length == 9 && payload[0] == TYPE_WATERMARK;
  }

  private static byte[] encodeWatermark(PerasRoundNo floor) {
    return ByteBuffer.allocate(9).put(TYPE_WATERMARK).putLong(floor.value()).array();
  }

  private static long decodeWatermark(byte[] payload) {
    return ByteBuffer.wrap(payload, 1, 8).getLong();
  }

  private void ensureNotTainted() throws IOException {
    if (tainted.get()) {
      throw new IOException(
          "peras own-vote WAL is tainted by a failed append; reopen/recovery required before further mutation");
    }
  }

  private static byte[] encodePayload(StoredOwnVote stored) {
    byte[] voteBytes = stored.vote().encode();
    ByteBuffer buf = ByteBuffer.allocate(8 + 1 + POOL_ID_LEN + voteBytes.length);
    buf.putLong(stored.roundNo().value());
    buf.put((byte) POOL_ID_LEN);
    buf.put(stored.poolId());
    buf.put(voteBytes);
    return buf.array();
  }

  private static StoredOwnVote decodePayload(byte[] payload) {
    if (payload.length < 8 + 1 + POOL_ID_LEN + 1) {
      throw new IllegalArgumentException("own-vote payload too short: " + payload.length);
    }
    ByteBuffer buf = ByteBuffer.wrap(payload);
    long round = buf.getLong();
    int poolLen = buf.get() & 0xFF;
    if (poolLen != POOL_ID_LEN) {
      throw new IllegalArgumentException("own-vote poolId length " + poolLen);
    }
    byte[] poolId = new byte[POOL_ID_LEN];
    buf.get(poolId);
    byte[] voteBytes = new byte[buf.remaining()];
    buf.get(voteBytes);
    PerasVote vote = PerasVote.decode(voteBytes);
    return new StoredOwnVote(new PerasRoundNo(round), poolId, vote);
  }

  private void ensureOpen() {
    if (closed) {
      throw new IllegalStateException("PerasOwnVoteWal is closed");
    }
  }

  /**
   * Durably record {@code vote} for {@code poolId}. Identical re-record is an idempotent return
   * of the existing receipt; a conflicting vote for the same {@code (roundNo, poolId)} throws
   * {@link EquivocationPreventedException} before anything is signed deeper or written.
   */
  public synchronized StoredOwnVote recordOwnVote(byte[] poolId, PerasVote vote) throws IOException {
    ensureOpen();
    ensureNotTainted();
    Objects.requireNonNull(vote, "vote");
    if (vote.roundNo().compareTo(compactedFloorRound) < 0) {
      throw new EquivocationPreventedException(
          "refusing to record own vote for compacted round " + vote.roundNo().unsignedValue()
              + " below durable compactedFloorRound " + compactedFloorRound.unsignedValue()
              + ": anti-equivocation WAL");
    }
    byte[] pool = requirePoolId(poolId);
    Key key = new Key(vote.roundNo(), hex(pool));
    StoredOwnVote existing = byKey.get(key);
    if (existing != null) {
      if (existing.vote().equals(vote)) {
        return existing;
      }
      throw new EquivocationPreventedException(
          "refusing to record a second, different own vote for (round="
              + vote.roundNo().unsignedValue()
              + ", poolId=" + hex(pool) + "): anti-equivocation WAL");
    }
    StoredOwnVote stored = new StoredOwnVote(vote.roundNo(), pool, vote);
    // Durable BEFORE visible: append + fsync, then publish. Never publish first.
    PerasWalSupport.appendFramed(dataChannel, MAGIC, encodePayload(stored), tainted);
    byKey.put(key, stored);
    return stored;
  }

  /** The recorded own vote for {@code (roundNo, poolId)}, if any. */
  public synchronized Optional<StoredOwnVote> ownVote(PerasRoundNo roundNo, byte[] poolId) {
    ensureOpen();
    Objects.requireNonNull(roundNo, "roundNo");
    return Optional.ofNullable(byKey.get(new Key(roundNo, hex(requirePoolId(poolId)))));
  }

  /** All retained own votes at rounds {@code >= minRound} (unsigned), oldest round first. */
  public synchronized List<StoredOwnVote> activeOwnVotes(PerasRoundNo minRound) {
    ensureOpen();
    Objects.requireNonNull(minRound, "minRound");
    List<StoredOwnVote> out = new ArrayList<>();
    for (StoredOwnVote stored : byKey.values()) {
      if (stored.roundNo().compareTo(minRound) >= 0) {
        out.add(stored);
      }
    }
    out.sort(Comparator.comparing(StoredOwnVote::roundNo));
    return List.copyOf(out);
  }

  /** Number of retained own votes. */
  public synchronized int size() {
    ensureOpen();
    return byKey.size();
  }

  /** Durable compaction floor: own votes for rounds below it are refused (unsigned). */
  public synchronized PerasRoundNo compactedFloorRound() {
    ensureOpen();
    return compactedFloorRound;
  }

  /**
   * Atomically rewrite the log keeping only rounds {@code >= minRetainedRound}: temp file +
   * {@code force(true)} + atomic move + parent-directory fsync, then reopen the append channel.
   * The rewritten log starts with a watermark frame carrying the new monotonic floor; {@code
   * byKey} and the floor are published only after the move and directory fsync succeed.
   */
  public synchronized void compact(PerasRoundNo minRetainedRound) throws IOException {
    ensureOpen();
    ensureNotTainted();
    Objects.requireNonNull(minRetainedRound, "minRetainedRound");
    Path tmp = dir.resolve(DATA_FILE + ".compacting");
    PerasRoundNo newFloor = maxUnsigned(compactedFloorRound, minRetainedRound);
    List<StoredOwnVote> survivors = activeOwnVotes(minRetainedRound);
    boolean moved = false;
    try {
      try (FileChannel tmpChannel =
          FileChannel.open(
              tmp,
              StandardOpenOption.CREATE,
              StandardOpenOption.TRUNCATE_EXISTING,
              StandardOpenOption.WRITE)) {
        long pos = 0L;
        byte[] watermark = PerasWalSupport.frame(MAGIC, encodeWatermark(newFloor));
        ByteBuffer wbuf = ByteBuffer.wrap(watermark);
        while (wbuf.hasRemaining()) {
          int written = tmpChannel.write(wbuf, pos);
          if (written <= 0) {
            throw new IOException("peras WAL compaction write made no progress at offset " + pos);
          }
          pos += written;
        }
        for (StoredOwnVote stored : survivors) {
          byte[] framed = PerasWalSupport.frame(MAGIC, encodePayload(stored));
          ByteBuffer buf = ByteBuffer.wrap(framed);
          while (buf.hasRemaining()) {
            int written = tmpChannel.write(buf, pos);
            if (written <= 0) {
              throw new IOException("peras WAL compaction write made no progress at offset " + pos);
            }
            pos += written;
          }
        }
        tmpChannel.force(true);
      }
      dataChannel.close();
      // Fail closed on AtomicMoveNotSupportedException: a non-atomic fallback move can unlink
      // the live WAL before copying, erasing all anti-equivocation history on a crash.
      Files.move(tmp, dataPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      moved = true;
      PerasWalSupport.syncDir(dir);
      dataChannel =
          FileChannel.open(
              dataPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
      // Publish strictly after move + directory fsync succeeded.
      byKey.clear();
      for (StoredOwnVote stored : survivors) {
        byKey.put(new Key(stored.roundNo(), hex(stored.poolId())), stored);
      }
      compactedFloorRound = newFloor;
    } catch (IOException | RuntimeException e) {
      if (moved) {
        // The move already replaced the durable log, but the publish below never ran (e.g.
        // syncDir threw after moved=true): disk and memory may now diverge — fail closed.
        tainted.set(true);
      }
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
