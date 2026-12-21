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
import java.nio.file.AtomicMoveNotSupportedException;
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
 * <p><b>Recovery.</b> Opening scans the log, verifies every CRC32C, truncates a torn/corrupt
 * tail (a mid-write crash), and reloads all retained own votes, so a restarted voter re-diffuses
 * active-round votes via {@link #activeOwnVotes(PerasRoundNo)} instead of silently withholding
 * (which could itself force a cooldown) — and can never sign a conflicting second vote.
 *
 * <p><b>Compaction.</b> {@link #compact(PerasRoundNo)} atomically rewrites survivors
 * ({@code round >= minRetainedRound}) through a temp file + {@code force(true)} + {@code
 * ATOMIC_MOVE} + parent-directory fsync.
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

  private final Path dir;
  private final Path dataPath;
  private final FileChannel lockChannel;
  private final FileLock lock;
  private FileChannel dataChannel;
  private final Map<Key, StoredOwnVote> byKey = new LinkedHashMap<>();
  private boolean closed;

  private PerasOwnVoteWal(Path dir, FileChannel lockChannel, FileLock lock, FileChannel dataChannel) {
    this.dir = dir;
    this.dataPath = dir.resolve(DATA_FILE);
    this.lockChannel = lockChannel;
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
      PerasOwnVoteWal wal = new PerasOwnVoteWal(dir, lockChannel, lock, dataChannel);
      if (created) {
        PerasWalSupport.syncDir(dir);
      }
      PerasWalSupport.Scan scan = PerasWalSupport.scan(dataChannel, MAGIC);
      if (scan.lastGoodOffset() < dataChannel.size()) {
        dataChannel.truncate(scan.lastGoodOffset());
        dataChannel.force(true);
      }
      for (byte[] payload : scan.payloads()) {
        StoredOwnVote stored;
        try {
          stored = decodePayload(payload);
        } catch (RuntimeException malformed) {
          // A CRC-valid payload this build cannot decode (e.g. a future format) must not be
          // silently dropped into equivocation risk: fail closed at open.
          throw new IOException("peras own-vote WAL record undecodable", malformed);
        }
        // First committed record wins; our writer never appends a conflicting second record.
        wal.byKey.putIfAbsent(new Key(stored.roundNo(), hex(stored.poolId())), stored);
      }
      return wal;
    } catch (IOException | RuntimeException e) {
      dataChannel.close();
      lock.close();
      lockChannel.close();
      throw e;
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
    Objects.requireNonNull(vote, "vote");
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
    PerasWalSupport.appendFramed(dataChannel, MAGIC, encodePayload(stored));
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

  /**
   * Atomically rewrite the log keeping only rounds {@code >= minRetainedRound}: temp file +
   * {@code force(true)} + atomic move + parent-directory fsync, then reopen the append channel.
   */
  public synchronized void compact(PerasRoundNo minRetainedRound) throws IOException {
    ensureOpen();
    Objects.requireNonNull(minRetainedRound, "minRetainedRound");
    Path tmp = dir.resolve(DATA_FILE + ".compacting");
    List<StoredOwnVote> survivors = activeOwnVotes(minRetainedRound);
    try (FileChannel tmpChannel =
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.TRUNCATE_EXISTING,
            StandardOpenOption.WRITE)) {
      for (StoredOwnVote stored : survivors) {
        byte[] framed = PerasWalSupport.frame(MAGIC, encodePayload(stored));
        ByteBuffer buf = ByteBuffer.wrap(framed);
        long pos = tmpChannel.size();
        while (buf.hasRemaining()) {
          pos += tmpChannel.write(buf, pos);
        }
      }
      tmpChannel.force(true);
    }
    dataChannel.close();
    try {
      try {
        Files.move(tmp, dataPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (AtomicMoveNotSupportedException notSupported) {
        Files.move(tmp, dataPath, StandardCopyOption.REPLACE_EXISTING);
      }
      PerasWalSupport.syncDir(dir);
    } finally {
      dataChannel =
          FileChannel.open(
              dataPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
      byKey.clear();
      for (StoredOwnVote stored : survivors) {
        byKey.put(new Key(stored.roundNo(), hex(stored.poolId())), stored);
      }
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
