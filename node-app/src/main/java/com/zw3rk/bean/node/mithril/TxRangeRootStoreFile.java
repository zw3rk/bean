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

import com.zw3rk.bean.crypto.Blake2s;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The {@code ctx-ranges.bin} / {@code ctx-ranges.ckpt}-backed {@link TxRangeRootStore} — the
 * <b>canonical</b> implementation (round-2 architect decision item 3, plan §8: "{@code
 * TxRangeRootStore}: MW3's implementation is canonical"). Implements the frozen interface's v2
 * format exactly as its class Javadoc specifies: variable-length {@link RangeRoot} records (32- or
 * 64-byte roots), the {@link #appendEmpty} empty-range primitive, the fail-closed/bounded-
 * uncommitted-tail open policy, and an explicit {@link #rebuild} recovery operation — and builds
 * every peak list exclusively through {@link MithrilMmr#appendLeaves}/{@link MithrilMmr#bag}
 * (round-2 item 5), never a duplicated merge/bag loop. One instance owns both files under a given
 * directory (normally {@code <db>/mithril/}) for its whole lifetime.
 *
 * <h2>Crash safety</h2>
 *
 * <p>{@link #append} writes the new {@link RangeRoot} record to {@code ctx-ranges.bin} and forces
 * it to disk <b>before</b> the in-memory state advances or the checkpoint is rewritten; {@link
 * #appendEmpty} touches only the checkpoint (there is no record to write). The checkpoint itself is
 * written to a sibling temp file, forced, then atomically renamed over {@code ctx-ranges.ckpt}
 * (POSIX {@code rename} is atomic on the same filesystem) — exactly the frozen interface's stated
 * write order.
 *
 * <h2>Open: validate the committed prefix, tolerate at most one uncommitted record</h2>
 *
 * <p>Because v2 records are variable-length, the committed prefix's end byte offset cannot be
 * computed by multiplying a record count by a fixed stride — {@link #open} must walk every
 * committed record once, decoding each via {@link RangeRoot#decode} (cheap: a sequential scan, done
 * once per process lifetime). The frozen interface's refuse/tolerate rule (class Javadoc, "Write
 * order and the bounded uncommitted tail") is applied exactly: refuse when the checkpoint is
 * missing while data exists, or data is missing while the checkpoint exists (either direction of
 * that mismatch is refused — never guessed as "trivially empty"), when any record inside the
 * committed prefix fails to decode, or when more than one record lies beyond it (more than {@link
 * #MAX_RECORD_SIZE} bytes, or one complete record followed by any further byte); otherwise an
 * uncommitted tail of at most one record is logged once at {@code WARNING}, never read, and
 * truncated at once. {@link #rebuild} is the separate, explicit, operator-invoked recovery path the
 * interface's Javadoc describes for when {@link #open} refuses.
 */
public final class TxRangeRootStoreFile implements TxRangeRootStore, AutoCloseable {

  private static final String DATA_FILE = "ctx-ranges.bin";
  private static final String CHECKPOINT_FILE = "ctx-ranges.ckpt";
  private static final System.Logger LOG = System.getLogger(TxRangeRootStoreFile.class.getName());

  private static final java.util.concurrent.atomic.AtomicBoolean FSYNC_DIR_WARNED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /**
   * {@code start(8) + rootLen(1) + root(<= RAW_SINGLE_LEAF_SIZE)} — the largest possible record.
   */
  private static final int MAX_RECORD_SIZE = 8 + 1 + RAW_SINGLE_LEAF_SIZE;

  private final java.nio.channels.FileChannel data;
  private final boolean batched; // off-box batch durability: see openBatched / commit
  private final Faults faults;
  private boolean uncommitted; // batched only: state advanced past the last commit
  private final Path checkpointPath;
  private final int networkMagic;

  // In-memory mirror of the checkpoint, advanced only after a successful checkpoint commit.
  private long recordCount;
  private long settledEnd;

  // The committed prefix's byte length (HEADER_SIZE + the sum of every committed record's own
  // encodedSize()). Variable-length records mean this cannot be recovered by multiplying
  // recordCount by a fixed stride, so it is tracked explicitly rather than recomputed per call.
  private long dataEndOffset;

  // Running total of the nanoseconds append/appendEmpty spent making state durable (record force,
  // checkpoint write+force+rename+directory sync). Instrumentation only (history backfill timers).
  private long durabilityNanos;

  // Built and maintained exclusively via MithrilMmr.appendLeaves/bag (round-2 item 5) — never a
  // duplicated merge/bag loop. Replaced wholesale (immutable List) on every append.
  private List<MithrilMmr.Peak> peaks;

  private TxRangeRootStoreFile(
      java.nio.channels.FileChannel data,
      Path checkpointPath,
      int networkMagic,
      long recordCount,
      long settledEnd,
      long dataEndOffset,
      List<MithrilMmr.Peak> peaks,
      boolean batched,
      Faults faults) {
    this.batched = batched;
    this.faults = faults;
    this.data = data;
    this.checkpointPath = checkpointPath;
    this.networkMagic = networkMagic;
    this.recordCount = recordCount;
    this.settledEnd = settledEnd;
    this.dataEndOffset = dataEndOffset;
    this.peaks = peaks;
  }

  /**
   * Open the store under {@code dir} (created if missing). {@code networkMagic} is checked against
   * an existing store's header and stamped into a freshly created one.
   *
   * @throws IOException on any I/O failure, or any condition the class Javadoc's fail-closed policy
   *     refuses (missing/CRC-invalid checkpoint, a checkpoint/data existence mismatch in either
   *     direction, a record inside the committed prefix that fails to decode, a wrong {@code
   *     networkMagic}, a header that fails to validate (v1, bad magic: the cause is chained), or
   *     more than one record beyond the committed prefix: over {@link #MAX_RECORD_SIZE} bytes, or a
   *     complete record plus any further byte; a tolerated tail is truncated, not kept) —
   *     deliberately loud rather than silently discarding or fabricating history: corruption here
   *     is an operator event (recoverable via {@link #rebuild}), not an ordinary {@code
   *     *_UNAVAILABLE}. Two refusals come from cross-checking the checkpoint against the data: its
   *     peaks disagree with the peaks walked from the records, and its settledEnd is below the end
   *     of the last committed record.
   */
  public static TxRangeRootStoreFile open(Path dir, int networkMagic) throws IOException {
    return open(dir, networkMagic, false, Faults.NONE);
  }

  /**
   * Open for the off-box history backfill's <b>batch durability</b> (S3a): {@link #append} and
   * {@link #appendEmpty} write and advance in memory but make nothing durable; {@link #commit}
   * forces the data file and then replaces the checkpoint atomically, once per batch (the
   * backfill's chunk). A crash between commits leaves any number of records beyond the committed
   * prefix, so this open <b>truncates any uncommitted tail</b> (logged at {@code WARNING}) where
   * {@link #open} refuses more than one record. Everything inside the committed prefix is validated
   * exactly as {@link #open} does. The node never uses this: its appender keeps the per-append
   * durability and the refusal policy of {@link #open}. Files written this way have the v2 format
   * byte for byte; once committed they open with {@link #open}.
   */
  public static TxRangeRootStoreFile openBatched(Path dir, int networkMagic) throws IOException {
    return open(dir, networkMagic, true, Faults.NONE);
  }

  /** Test seam: {@link #openBatched} with a fault injector on every write/force/rename step. */
  static TxRangeRootStoreFile openBatched(Path dir, int networkMagic, Faults faults)
      throws IOException {
    return open(dir, networkMagic, true, faults);
  }

  /** Test seam: {@link #open} (per-append durability) with a fault injector. */
  static TxRangeRootStoreFile open(Path dir, int networkMagic, Faults faults) throws IOException {
    return open(dir, networkMagic, false, faults);
  }

  /**
   * Fault injection for crash tests: called with the name of each durable step just BEFORE it
   * happens ({@code data.write}, {@code data.force}, {@code ckpt.write}, {@code ckpt.force}, {@code
   * ckpt.rename}, {@code ckpt.dirsync}, {@code commit.done}); throwing simulates a kill at that
   * point. {@link #NONE} (the production value) does nothing.
   */
  @FunctionalInterface
  interface Faults {
    Faults NONE = step -> {};

    void at(String step) throws IOException;
  }

  private static TxRangeRootStoreFile open(
      Path dir, int networkMagic, boolean batched, Faults faults) throws IOException {
    Files.createDirectories(dir);
    Path dataPath = dir.resolve(DATA_FILE);
    Path checkpointPath = dir.resolve(CHECKPOINT_FILE);
    boolean dataExists = Files.exists(dataPath);
    boolean checkpointExists = Files.exists(checkpointPath);

    if (!dataExists && !checkpointExists) {
      return createFresh(dataPath, checkpointPath, networkMagic, batched, faults);
    }
    if (dataExists && !checkpointExists) {
      throw new IOException(
          "ctx-ranges.ckpt is missing but ctx-ranges.bin exists -- refusing per the fail-closed"
              + " corruption policy (round-2 architect decision item 4, plan section 8): a missing"
              + " checkpoint while data exists is never treated as 'trivially empty', since the"
              + " data file may hold records this checkpoint's loss would silently discard. Run the"
              + " explicit rebuild operation (TxRangeRootStoreFile#rebuild) to recover.");
    }
    if (!dataExists) {
      throw new IOException(
          "ctx-ranges.bin is missing but ctx-ranges.ckpt exists -- refusing rather than silently"
              + " recreating an empty store and overwriting this checkpoint's committed state"
              + " without any evidence the store is actually empty.");
    }

    java.nio.channels.FileChannel dataCh =
        java.nio.channels.FileChannel.open(
            dataPath, StandardOpenOption.READ, StandardOpenOption.WRITE);
    try {
      byte[] checkpointBytes = Files.readAllBytes(checkpointPath);
      Checkpoint checkpoint;
      try {
        checkpoint = Checkpoint.decode(checkpointBytes);
      } catch (IllegalArgumentException e) {
        throw new IOException("ctx-ranges.ckpt failed to validate: " + e.getMessage(), e);
      }

      byte[] headerBytes = readFully(dataCh, 0, HEADER_SIZE);
      Header header = decodeHeader(headerBytes);
      if (header.networkMagic() != networkMagic) {
        throw new IOException(
            "ctx-ranges.bin: networkMagic "
                + header.networkMagic()
                + " != expected "
                + networkMagic
                + " (a store from the wrong network must never be read as this one's)");
      }

      // Walk the committed prefix sequentially in ONE streamed pass (a 1 MiB buffer over the
      // channel, not two positional reads per record): records are variable-length, so there is no
      // way to locate record N's byte offset without decoding every record before it. Validates
      // every record inside the committed prefix via RangeRoot#decode and folds each leaf into an
      // MMR so the checkpoint's peaks and settledEnd are cross-checked against the records
      // themselves (REVIEW follow-up: a CRC-valid but stale or foreign checkpoint is refused).
      dataCh.position(HEADER_SIZE);
      DataInputStream in =
          new DataInputStream(
              new java.io.BufferedInputStream(
                  java.nio.channels.Channels.newInputStream(dataCh), 1 << 20));
      long offset = HEADER_SIZE;
      long lastEnd = 0;
      List<MithrilMmr.Peak> walkedPeaks = List.of();
      List<byte[]> pendingLeaves = new ArrayList<>();
      for (long i = 0; i < checkpoint.recordCount(); i++) {
        byte[] lenPrefix = new byte[9];
        try {
          in.readFully(lenPrefix);
        } catch (IOException e) {
          throw fewerRecordsThanCheckpoint(i, checkpoint, e);
        }
        int rootLen = lenPrefix[8] & 0xFF;
        if (rootLen != HASH_SIZE && rootLen != RAW_SINGLE_LEAF_SIZE) {
          throw new IOException(
              "ctx-ranges.bin: record "
                  + i
                  + " inside the committed prefix has an invalid root length "
                  + rootLen
                  + " -- corrupt record inside the committed prefix, refused (not self-healed)");
        }
        int total = 9 + rootLen;
        byte[] recordBytes = Arrays.copyOf(lenPrefix, total);
        try {
          in.readFully(recordBytes, 9, rootLen);
        } catch (IOException e) {
          throw fewerRecordsThanCheckpoint(i, checkpoint, e);
        }
        RangeRoot decoded;
        try {
          decoded = RangeRoot.decode(recordBytes);
        } catch (IllegalArgumentException e) {
          throw new IOException(
              "ctx-ranges.bin: record "
                  + i
                  + " inside the committed prefix fails to decode: "
                  + e.getMessage(),
              e);
        }
        pendingLeaves.add(mapLeaf(decoded.start(), decoded.root()));
        if (pendingLeaves.size() >= 4096) {
          walkedPeaks = MithrilMmr.appendLeaves(walkedPeaks, pendingLeaves);
          pendingLeaves.clear();
        }
        lastEnd = decoded.start() + BLOCK_RANGE_LENGTH;
        offset += total;
      }
      if (!pendingLeaves.isEmpty()) {
        walkedPeaks = MithrilMmr.appendLeaves(walkedPeaks, pendingLeaves);
      }
      if (lastEnd > checkpoint.settledEnd()) {
        throw new IOException(
            "ctx-ranges.ckpt settledEnd "
                + checkpoint.settledEnd()
                + " is below the end of the last committed record ("
                + lastEnd
                + ") -- the checkpoint is stale or foreign to this data file, refusing per the"
                + " fail-closed corruption policy; run the explicit rebuild operation to recover.");
      }
      if (!samePeaks(walkedPeaks, checkpoint.peaks())) {
        throw new IOException(
            "ctx-ranges.ckpt peaks disagree with the "
                + checkpoint.recordCount()
                + " records in ctx-ranges.bin -- the checkpoint is stale or foreign to this data"
                + " file, refusing per the fail-closed corruption policy; run the explicit rebuild"
                + " operation to recover.");
      }
      long committedEnd = offset;
      long fileSize = dataCh.size();
      long trailing = fileSize - committedEnd;
      if (batched && trailing > 0) {
        // A batch killed before its commit: any number of whole or torn records past the committed
        // prefix. None is covered by the checkpoint, so none is data.
        LOG.log(
            System.Logger.Level.WARNING,
            "ctx-ranges.bin: discarding "
                + trailing
                + " uncommitted byte(s) beyond the checkpoint's committed "
                + checkpoint.recordCount()
                + " records (an interrupted batch; never read, truncated now)");
        dataCh.truncate(committedEnd);
        dataCh.force(true);
        trailing = 0;
      }
      if (trailing > MAX_RECORD_SIZE) {
        throw new IOException(
            "ctx-ranges.bin has "
                + trailing
                + " bytes beyond its committed "
                + checkpoint.recordCount()
                + " records -- more than one record's worth (max "
                + MAX_RECORD_SIZE
                + ") lies beyond the committed prefix, refusing per the fail-closed corruption"
                + " policy (round-2 architect decision item 4) rather than guessing how much to"
                + " discard");
      }
      if (trailing >= 9) {
        // A complete record plus any further byte is two records (one complete, one partial), which
        // one interrupted append can never produce: the exact frozen rule refuses it. The span's
        // own rootLen byte says how long its first record would be.
        int firstRootLen = readFully(dataCh, committedEnd + 8, 1)[0] & 0xFF;
        if ((firstRootLen == HASH_SIZE || firstRootLen == RAW_SINGLE_LEAF_SIZE)
            && trailing > 9L + firstRootLen) {
          throw new IOException(
              "ctx-ranges.bin has "
                  + trailing
                  + " bytes beyond its committed "
                  + checkpoint.recordCount()
                  + " records -- a complete record ("
                  + (9 + firstRootLen)
                  + " bytes) followed by more bytes is more than one record (complete or partial)"
                  + " beyond the committed prefix, refusing per the fail-closed corruption policy;"
                  + " nothing was truncated. Run the explicit rebuild operation to recover.");
        }
      }
      if (trailing > 0) {
        // At most one append is ever in flight at a time (append/appendEmpty are both
        // synchronized, and each append's own fsync completes before the next call starts), so
        // this is necessarily the one record that was mid-write when a crash happened — complete
        // or torn, but never more than one. Not data: never covered by the checkpoint, never read.
        LOG.log(
            System.Logger.Level.WARNING,
            "ctx-ranges.bin: discarding "
                + trailing
                + " uncommitted byte(s) beyond the checkpoint's committed "
                + checkpoint.recordCount()
                + " records (an interrupted append; never read, truncated now)");
        dataCh.truncate(committedEnd);
        dataCh.force(true);
      }

      return new TxRangeRootStoreFile(
          dataCh,
          checkpointPath,
          networkMagic,
          checkpoint.recordCount(),
          checkpoint.settledEnd(),
          committedEnd,
          toMithrilPeaks(checkpoint.peaks()),
          batched,
          faults);
    } catch (IOException | RuntimeException e) {
      closeQuietly(dataCh, e);
      throw e;
    }
  }

  /** Peak equality by height and node bytes ({@code Peak} is a record over a byte array). */
  private static boolean samePeaks(List<MithrilMmr.Peak> walked, List<Peak> checkpointPeaks) {
    if (walked.size() != checkpointPeaks.size()) {
      return false;
    }
    for (int i = 0; i < walked.size(); i++) {
      if (walked.get(i).height() != checkpointPeaks.get(i).height()
          || !Arrays.equals(walked.get(i).node(), checkpointPeaks.get(i).root())) {
        return false;
      }
    }
    return true;
  }

  private static IOException fewerRecordsThanCheckpoint(
      long walked, Checkpoint checkpoint, IOException cause) {
    return new IOException(
        "ctx-ranges.bin holds fewer complete records ("
            + walked
            + ") than its checkpoint claims ("
            + checkpoint.recordCount()
            + ") -- external corruption inside the committed prefix",
        cause);
  }

  /** {@link Header#decode} with its unchecked refusal surfaced as the documented IOException. */
  private static Header decodeHeader(byte[] headerBytes) throws IOException {
    try {
      return Header.decode(headerBytes);
    } catch (IllegalArgumentException e) {
      throw new IOException(e.getMessage(), e);
    }
  }

  private static TxRangeRootStoreFile createFresh(
      Path dataPath, Path checkpointPath, int networkMagic, boolean batched, Faults faults)
      throws IOException {
    java.nio.channels.FileChannel dataCh =
        java.nio.channels.FileChannel.open(
            dataPath,
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE);
    try {
      Header header = new Header(networkMagic, BLOCK_RANGE_LENGTH, LEAF_KIND_CARDANO_TRANSACTIONS);
      writeFully(dataCh, 0, header.encode());
      dataCh.force(true);
      Checkpoint empty = new Checkpoint(0, 0, List.of());
      atomicWriteCheckpoint(checkpointPath, empty);
      return new TxRangeRootStoreFile(
          dataCh, checkpointPath, networkMagic, 0, 0, HEADER_SIZE, List.of(), batched, faults);
    } catch (IOException | RuntimeException e) {
      closeQuietly(dataCh, e);
      throw e;
    }
  }

  /**
   * The explicit, operator-invoked recovery operation the frozen interface's class Javadoc
   * describes ("Explicit rebuild", round-2 architect decision item 4): replays every complete
   * record in {@code ctx-ranges.bin} from byte 0 — never trusting any existing {@code
   * ctx-ranges.ckpt} — discards only the single trailing span that fails to decode as a complete
   * record (logged at {@code WARNING} with its byte count), recomputes {@link #peaks()} exclusively
   * through {@link MithrilMmr#appendLeaves}, and writes a fresh checkpoint whose {@code settledEnd}
   * is the last surviving record's {@code end} (0 if none) — a lower bound only, never
   * upward-adjusted (an empty window beyond the last record is unrecoverable from the data file
   * alone). A record whose {@code start} is not {@code BLOCK_RANGE_LENGTH}-aligned or lies below
   * the previous record's end is treated as the start of the undecodable span. Not reachable from
   * {@link #open} and never invoked automatically; a caller runs this only after {@link #open} has
   * refused.
   *
   * <p><b>Limit:</b> the format has no per-record CRC, so a full-length record whose root bytes are
   * torn is accepted as a valid record. The guard is the S3 check of the full root against a
   * certificate, not this method.
   *
   * <p>A corrupt but grid-aligned {@code start} is also accepted: it moves {@code settledEnd}
   * forward and every later genuine record is discarded as the undecodable span (probe: a 10-record
   * store with record 3's start set to 15000000 rebuilds to records=4, settledEnd=15000015, 246
   * bytes discarded).
   *
   * <p>A data file shorter than the header is an interrupted creation (it holds no record): a fresh
   * header and the empty checkpoint are written, with a {@code WARNING}.
   *
   * @throws IOException if {@code ctx-ranges.bin} does not exist, or a full-length header fails to
   *     validate (v1 or bad magic, cause chained, nothing rewritten) — rebuild recovers a
   *     corrupt/missing checkpoint, an over-long uncommitted tail or an interrupted creation, not a
   *     missing data file or a foreign header
   */
  public static TxRangeRootStoreFile rebuild(Path dir, int networkMagic) throws IOException {
    Path dataPath = dir.resolve(DATA_FILE);
    Path checkpointPath = dir.resolve(CHECKPOINT_FILE);
    java.nio.channels.FileChannel dataCh =
        java.nio.channels.FileChannel.open(
            dataPath, StandardOpenOption.READ, StandardOpenOption.WRITE);
    try {
      if (dataCh.size() < HEADER_SIZE) {
        // An interrupted createFresh: the header was not yet durable, so the file holds no record
        // (it is shorter than a header) and the checkpoint was never written. Recreate the empty
        // store; nothing is lost.
        LOG.log(
            System.Logger.Level.WARNING,
            "rebuild: ctx-ranges.bin is "
                + dataCh.size()
                + " byte(s), shorter than its "
                + HEADER_SIZE
                + "-byte header -- an interrupted creation that holds no record; recreating the"
                + " empty store");
        dataCh.truncate(0);
        writeFully(
            dataCh,
            0,
            new Header(networkMagic, BLOCK_RANGE_LENGTH, LEAF_KIND_CARDANO_TRANSACTIONS).encode());
        dataCh.force(true);
        atomicWriteCheckpoint(checkpointPath, new Checkpoint(0, 0, List.of()));
        return new TxRangeRootStoreFile(
            dataCh, checkpointPath, networkMagic, 0, 0, HEADER_SIZE, List.of(), false, Faults.NONE);
      }
      byte[] headerBytes = readFully(dataCh, 0, HEADER_SIZE);
      Header header = decodeHeader(headerBytes);
      if (header.networkMagic() != networkMagic) {
        throw new IOException(
            "ctx-ranges.bin: networkMagic "
                + header.networkMagic()
                + " != expected "
                + networkMagic
                + " -- refusing to rebuild a store for the wrong network");
      }
      long fileSize = dataCh.size();
      long offset = HEADER_SIZE;
      long recordCount = 0;
      long settledEndRebuilt = 0;
      List<MithrilMmr.Peak> rebuiltPeaks = List.of();
      while (offset < fileSize) {
        long remaining = fileSize - offset;
        Long total = null;
        RangeRoot record = null;
        if (remaining >= 9) {
          byte[] lenPrefix = readFully(dataCh, offset, 9);
          int rootLen = lenPrefix[8] & 0xFF;
          if ((rootLen == HASH_SIZE || rootLen == RAW_SINGLE_LEAF_SIZE)
              && remaining >= 9 + (long) rootLen) {
            total = 9L + rootLen;
            byte[] recordBytes = readFully(dataCh, offset, total.intValue());
            try {
              record = RangeRoot.decode(recordBytes);
            } catch (IllegalArgumentException ignored) {
              record = null;
            }
            // A decodable record must also sit on the window grid and not below the previous
            // record's end: otherwise the Checkpoint constructor would throw (unaligned) or
            // settledEnd would move backwards and break the ascending order rebuildPeaksAt relies
            // on. Such a record starts the undecodable span (logged and truncated below).
            if (record != null
                && (record.start() % BLOCK_RANGE_LENGTH != 0
                    || record.start() < settledEndRebuilt)) {
              record = null;
            }
          }
        }
        if (record == null) {
          // A record is at most 73 bytes (9-byte prefix + 64-byte root): a shorter span is a torn
          // trailing record; a longer one is an undecodable span (mid-file corruption discards
          // every later record too).
          LOG.log(
              System.Logger.Level.WARNING,
              "rebuild: discarding "
                  + (remaining <= MAX_RECORD_SIZE
                      ? "a torn trailing record of "
                      : "an undecodable span of ")
                  + remaining
                  + " bytes at offset "
                  + offset
                  + " (ctx-ranges.bin)");
          break;
        }
        rebuiltPeaks =
            MithrilMmr.appendLeaves(rebuiltPeaks, List.of(mapLeaf(record.start(), record.root())));
        recordCount++;
        settledEndRebuilt = record.start() + BLOCK_RANGE_LENGTH;
        offset += total;
      }
      long discardedBytes = fileSize - offset;
      dataCh.truncate(offset);
      dataCh.force(true);
      LOG.log(
          System.Logger.Level.INFO,
          "rebuild: dir="
              + dir
              + " records="
              + recordCount
              + " settledEnd="
              + settledEndRebuilt
              + " discardedBytes="
              + discardedBytes);
      Checkpoint rebuiltCheckpoint =
          new Checkpoint(recordCount, settledEndRebuilt, toStorePeaks(rebuiltPeaks));
      atomicWriteCheckpoint(checkpointPath, rebuiltCheckpoint);
      return new TxRangeRootStoreFile(
          dataCh,
          checkpointPath,
          networkMagic,
          recordCount,
          settledEndRebuilt,
          offset,
          rebuiltPeaks,
          false,
          Faults.NONE);
    } catch (IOException | RuntimeException e) {
      closeQuietly(dataCh, e);
      throw e;
    }
  }

  @Override
  public synchronized void append(long start, byte[] root) throws IOException {
    // Frozen interface (REVIEW round-2, Low, now the stated contract): start must equal
    // settledEnd() EXACTLY, not merely be greater than the last appended start — a caller cannot
    // skip ahead over an unrecorded window; appendEmpty is the only way to advance past one.
    if (start != settledEnd) {
      throw new IllegalArgumentException(
          "append: start " + start + " must equal settledEnd() exactly (" + settledEnd + ")");
    }
    if (start % BLOCK_RANGE_LENGTH != 0) {
      throw new IllegalArgumentException(
          "append: start "
              + start
              + " is not a multiple of BLOCK_RANGE_LENGTH ("
              + BLOCK_RANGE_LENGTH
              + ")");
    }
    RangeRoot record = new RangeRoot(start, root); // validates root length 32|64, clones it
    byte[] encoded = record.encode();
    if (batched) {
      faults.at("data.write");
      writeFully(data, dataEndOffset, encoded);
      peaks = MithrilMmr.appendLeaves(peaks, List.of(mapLeaf(start, record.root())));
      recordCount++;
      dataEndOffset += encoded.length;
      settledEnd = start + BLOCK_RANGE_LENGTH;
      uncommitted = true;
      return;
    }
    faults.at("data.write");
    writeFully(data, dataEndOffset, encoded);
    long forceStart = System.nanoTime();
    faults.at("data.force");
    data.force(true); // the record's bytes are durable before anything observes the new state
    durabilityNanos += System.nanoTime() - forceStart;

    // Supervisor review: compute the NEW state in locals and commit the checkpoint BEFORE
    // publishing any of it to the fields -- matching the field comment's own stated contract
    // ("advanced only after a successful checkpoint commit"). If atomicWriteCheckpoint throws
    // (e.g. ENOSPC), the fields below must be untouched, so a caller's retry of this exact same
    // append() is accepted (start == settledEnd()) rather than rejected, and writes its record at
    // the same dataEndOffset rather than past it.
    byte[] leaf = mapLeaf(start, record.root());
    List<MithrilMmr.Peak> newPeaks =
        MithrilMmr.appendLeaves(peaks, List.of(leaf)); // round-2 item 5: the shared MMR seam
    long newRecordCount = recordCount + 1;
    long newDataEndOffset = dataEndOffset + encoded.length;
    long newSettledEnd = start + BLOCK_RANGE_LENGTH;
    long ckptStart = System.nanoTime();
    atomicWriteCheckpoint(
        checkpointPath,
        new Checkpoint(newRecordCount, newSettledEnd, toStorePeaks(newPeaks)),
        faults);
    faults.at("commit.done");
    durabilityNanos += System.nanoTime() - ckptStart;
    peaks = newPeaks;
    recordCount = newRecordCount;
    dataEndOffset = newDataEndOffset;
    settledEnd = newSettledEnd;
  }

  @Override
  public synchronized void appendEmpty(long windowStart) throws IOException {
    if (windowStart != settledEnd) {
      throw new IllegalArgumentException(
          "appendEmpty: windowStart "
              + windowStart
              + " must equal settledEnd() exactly ("
              + settledEnd
              + ")");
    }
    if (windowStart % BLOCK_RANGE_LENGTH != 0) {
      throw new IllegalArgumentException(
          "appendEmpty: windowStart "
              + windowStart
              + " is not a multiple of BLOCK_RANGE_LENGTH ("
              + BLOCK_RANGE_LENGTH
              + ")");
    }
    // No RangeRoot record and no MMR leaf (round-2 item 2): an empty window is not a leaf, matching
    // upstream's own empty-range skip. Only settledEnd advances; the data file is untouched, so a
    // crash before the checkpoint commit is trivially idempotent on retry. Supervisor review: the
    // field is published only AFTER the checkpoint write succeeds, same reasoning as append().
    long newSettledEnd = windowStart + BLOCK_RANGE_LENGTH;
    if (batched) {
      settledEnd = newSettledEnd;
      uncommitted = true;
      return;
    }
    long ckptStart = System.nanoTime();
    atomicWriteCheckpoint(
        checkpointPath, new Checkpoint(recordCount, newSettledEnd, toStorePeaks(peaks)), faults);
    faults.at("commit.done");
    durabilityNanos += System.nanoTime() - ckptStart;
    settledEnd = newSettledEnd;
  }

  /**
   * Make everything appended since the last commit durable: force the data file, then replace the
   * checkpoint atomically (temp file, force, rename, directory sync). The record bytes are durable
   * before any checkpoint covers them, so a kill at any step leaves the previous committed state
   * (the checkpoint is replaced atomically) or the new one. A no-op on a store opened with {@link
   * #open}, whose appends are already durable, and when nothing is pending.
   */
  public synchronized void commit() throws IOException {
    if (!batched || !uncommitted) {
      return;
    }
    long start = System.nanoTime();
    faults.at("data.force");
    data.force(true);
    atomicWriteCheckpoint(
        checkpointPath, new Checkpoint(recordCount, settledEnd, toStorePeaks(peaks)), faults);
    uncommitted = false;
    durabilityNanos += System.nanoTime() - start;
    faults.at("commit.done");
  }

  /** Nanoseconds spent so far making appends durable (instrumentation; monotonic). */
  public synchronized long durabilityNanos() {
    return durabilityNanos;
  }

  @Override
  public synchronized List<Peak> peaks() {
    return toStorePeaks(peaks);
  }

  @Override
  public synchronized long settledEnd() {
    return settledEnd;
  }

  @Override
  public synchronized byte[] rootWithTail(List<RangeRoot> tail) {
    if (tail == null) {
      throw new IllegalArgumentException("tail must not be null");
    }
    List<MithrilMmr.Peak> working = peaks;
    long previousStart = -1;
    boolean first = true;
    for (RangeRoot r : tail) {
      if (r.start() % BLOCK_RANGE_LENGTH != 0) {
        throw new IllegalArgumentException(
            "rootWithTail: tail element start " + r.start() + " is not BLOCK_RANGE_LENGTH-aligned");
      }
      if (r.start() < settledEnd) {
        throw new IllegalArgumentException(
            "rootWithTail: tail element start "
                + r.start()
                + " is below settledEnd() "
                + settledEnd
                + " — already appended, would double-count");
      }
      // Frozen interface (REVIEW round-5, Medium #2): strictly ascending, no duplicate — but a GAP
      // is allowed (an already-decided-empty window the caller omitted), unlike v1's stricter
      // "no gap" reading this store's own append contract never actually required of a tail.
      if (!first && r.start() <= previousStart) {
        throw new IllegalArgumentException(
            "rootWithTail: tail element start "
                + r.start()
                + " is out of order or duplicates a prior tail element (previous start "
                + previousStart
                + ")");
      }
      working = MithrilMmr.appendLeaves(working, List.of(mapLeaf(r.start(), r.root())));
      previousStart = r.start();
      first = false;
    }
    if (working.isEmpty()) {
      throw new IllegalStateException(
          "rootWithTail: no settled ranges and an empty tail — no root");
    }
    return MithrilMmr.bag(working); // round-2 item 5: the shared MMR seam, not a duplicated loop
  }

  @Override
  public List<Peak> rebuildPeaksAt(long prefixEnd) {
    // REVIEW round-2 (Low): snapshot the two longs under the lock, then read OUTSIDE it in one bulk
    // read instead of one pread per record while holding the monitor — the committed byte range
    // [HEADER_SIZE, snapshotDataEnd) is immutable (append-only), so reading it lock-free is safe
    // regardless of what a concurrent append does past that point.
    long snapshotRecordCount;
    long snapshotDataEnd;
    synchronized (this) {
      snapshotRecordCount = recordCount;
      snapshotDataEnd = dataEndOffset;
    }
    if (snapshotRecordCount == 0) {
      return List.of();
    }
    long length = snapshotDataEnd - HEADER_SIZE;
    if (length < 0 || length > Integer.MAX_VALUE - 16) {
      throw new IllegalStateException(
          "rebuildPeaksAt: committed data (" + length + " bytes) is out of this method's bound");
    }
    byte[] buf;
    try {
      buf = readFully(data, HEADER_SIZE, (int) length);
    } catch (IOException e) {
      throw new UncheckedIOException("rebuildPeaksAt: failed to re-read ctx-ranges.bin", e);
    }
    List<MithrilMmr.Peak> rebuilt = List.of();
    int pos = 0;
    for (long i = 0; i < snapshotRecordCount; i++) {
      // NOD30-2: the committed prefix was validated at open, but a corrupt rootLen byte must
      // still fail closed here — never zero-pad via copyOfRange past the buffer, and never let a
      // short read surface as ArrayIndexOutOfBoundsException.
      if (pos + 9 > buf.length) {
        throw new IllegalStateException(
            "rebuildPeaksAt: record " + i + " prefix overruns the committed data");
      }
      long start = readLongBE(buf, pos);
      int rootLen = buf[pos + 8] & 0xFF;
      if (rootLen != HASH_SIZE && rootLen != RAW_SINGLE_LEAF_SIZE) {
        throw new IllegalStateException(
            "rebuildPeaksAt: record " + i + " has an invalid root length " + rootLen);
      }
      if (pos + 9 + rootLen > buf.length) {
        throw new IllegalStateException(
            "rebuildPeaksAt: record " + i + " root overruns the committed data");
      }
      if (start >= prefixEnd) {
        break; // records are ascending by start — nothing further can satisfy start < prefixEnd
      }
      byte[] root = Arrays.copyOfRange(buf, pos + 9, pos + 9 + rootLen);
      rebuilt = MithrilMmr.appendLeaves(rebuilt, List.of(mapLeaf(start, root)));
      pos += 9 + rootLen;
    }
    return toStorePeaks(rebuilt);
  }

  /**
   * The master-map leaf {@link #append} would compute for this range — {@code Blake2s256(ASCII
   * "{start}-{end}" || root)} — exposed read-only (no store I/O, no state) for real-data vector
   * tests that check one isolated historical range's leaf against a published proof without
   * replaying an entire from-genesis history: the frozen interface's exact {@code start ==
   * settledEnd()} append contract (round-2 architect decision item 1) makes driving a real store to
   * an arbitrary mainnet-scale {@code start} (e.g. block 14,022,495) via actual {@link
   * #append}/{@link #appendEmpty} calls impractical for a unit test, even though the leaf formula
   * itself — what this method isolates — is exactly what is under test.
   */
  static byte[] mapLeafFor(long start, byte[] root) {
    return mapLeaf(start, root);
  }

  /**
   * Bag an already-rebuilt peak list — e.g. {@link #rebuildPeaksAt}'s result — into one root, via
   * {@link MithrilMmr#bag} (round-2 item 5: no duplicated bag loop). Package-private: {@link
   * CtxMessageBuilder} uses this to finish a root for a beacon below the live settled frontier,
   * where {@link #rootWithTail} would otherwise silently bag the CURRENT (too-far-advanced) peaks.
   */
  static byte[] bag(List<Peak> peaksToBag) {
    return MithrilMmr.bag(toMithrilPeaks(peaksToBag));
  }

  @Override
  public void close() throws IOException {
    data.close();
  }

  // ---- internals --------------------------------------------------------------------------

  /** {@code Blake2s256(ASCII "{start}-{end}" ‖ root)} — the master-map leaf (frozen interface). */
  private static byte[] mapLeaf(long start, byte[] root) {
    String key = start + "-" + (start + BLOCK_RANGE_LENGTH);
    return Blake2s.hash256(key.getBytes(StandardCharsets.US_ASCII), root);
  }

  private static List<Peak> toStorePeaks(List<MithrilMmr.Peak> mmrPeaks) {
    List<Peak> converted = new ArrayList<>(mmrPeaks.size());
    for (MithrilMmr.Peak p : mmrPeaks) {
      converted.add(new Peak(p.height(), p.node()));
    }
    return List.copyOf(converted);
  }

  private static List<MithrilMmr.Peak> toMithrilPeaks(List<Peak> storePeaks) {
    List<MithrilMmr.Peak> converted = new ArrayList<>(storePeaks.size());
    for (Peak p : storePeaks) {
      converted.add(new MithrilMmr.Peak(p.height(), p.root()));
    }
    return List.copyOf(converted);
  }

  private static long readLongBE(byte[] buf, int offset) {
    long v = 0;
    for (int i = 0; i < 8; i++) {
      v = (v << 8) | (buf[offset + i] & 0xFFL);
    }
    return v;
  }

  private static void writeFully(java.nio.channels.FileChannel ch, long offset, byte[] bytes)
      throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(bytes);
    long pos = offset;
    while (buf.hasRemaining()) {
      // A zero or negative return is not progress (a closed or non-blocking channel): spinning
      // here would burn a core while the offset never advances, so fail loudly instead.
      int n = ch.write(buf, pos);
      if (n <= 0) {
        throw new IOException("short write to ctx-ranges.bin");
      }
      pos += n;
    }
  }

  private static byte[] readFully(java.nio.channels.FileChannel ch, long offset, int length)
      throws IOException {
    ByteBuffer buf = ByteBuffer.allocate(length);
    long pos = offset;
    while (buf.hasRemaining()) {
      int n = ch.read(buf, pos);
      if (n < 0) {
        throw new IOException(
            "ctx-ranges.bin: unexpected EOF reading " + length + " bytes at offset " + offset);
      }
      pos += n;
    }
    return buf.array();
  }

  /** Write-temp-then-atomic-rename so a crash never leaves a torn checkpoint (class Javadoc). */
  private static void atomicWriteCheckpoint(Path checkpointPath, Checkpoint checkpoint)
      throws IOException {
    atomicWriteCheckpoint(checkpointPath, checkpoint, Faults.NONE);
  }

  private static void atomicWriteCheckpoint(
      Path checkpointPath, Checkpoint checkpoint, Faults faults) throws IOException {
    faults.at("ckpt.write");
    Path tmp = checkpointPath.resolveSibling(checkpointPath.getFileName() + ".tmp");
    // NOD30-2: never write through a pre-existing symlink at the temp path (an attacker-planted
    // link would redirect the checkpoint write onto its target). NOFOLLOW_LINKS makes the open
    // itself refuse a link with an IOException instead of following it — while a stale regular
    // temp file (a crash between create and rename) is truncated and reused exactly as before,
    // and a non-creatable path still fails loudly.
    try (java.nio.channels.FileChannel tmpChannel =
        java.nio.channels.FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING,
            LinkOption.NOFOLLOW_LINKS)) {
      writeFully(tmpChannel, 0, checkpoint.encode());
      faults.at("ckpt.force");
      tmpChannel.force(true);
    }
    faults.at("ckpt.rename");
    Files.move(
        tmp, checkpointPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    faults.at("ckpt.dirsync");
    fsyncDirectory(checkpointPath.toAbsolutePath().getParent());
  }

  /**
   * Makes the rename durable. Best effort: the rename and the synced content are already in place,
   * so a filesystem that cannot open or force a directory (Windows, some network filesystems) is
   * tolerated with one WARNING per process rather than failing every append or write.
   */
  static void fsyncDirectory(Path dir) {
    try (java.nio.channels.FileChannel d =
        java.nio.channels.FileChannel.open(dir, StandardOpenOption.READ)) {
      d.force(true);
    } catch (IOException | UnsupportedOperationException e) {
      if (FSYNC_DIR_WARNED.compareAndSet(false, true)) {
        LOG.log(
            System.Logger.Level.WARNING,
            "mithril: directory fsync of "
                + dir
                + " failed ("
                + e
                + "); rename durability is"
                + " best effort on this filesystem (logged once)");
      }
    }
  }

  private static void closeQuietly(java.nio.channels.FileChannel ch, Throwable primary) {
    try {
      ch.close();
    } catch (IOException closeFailure) {
      primary.addSuppressed(closeFailure);
    }
  }
}
