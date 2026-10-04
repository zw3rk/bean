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
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;

/**
 * The {@code ctx-ranges.bin} / {@code ctx-ranges.ckpt}-backed {@link TxRangeRootStore} (MW3, plan
 * §5 S1, implementing the v1 format {@link TxRangeRootStore} freezes). One instance owns both files
 * under a given directory (normally {@code <db>/mithril/}) for its whole lifetime.
 *
 * <h2>Crash safety</h2>
 *
 * <p>{@link #append} writes the new {@link RangeRoot} record to {@code ctx-ranges.bin} and forces
 * it to disk <b>before</b> the in-memory peaks/recordCount/settledEnd advance or the checkpoint is
 * rewritten. The checkpoint itself is written to a sibling temp file, forced, then atomically
 * renamed over {@code ctx-ranges.ckpt} (POSIX {@code rename} is atomic on the same filesystem), so
 * a crash mid-write of the checkpoint leaves either the old or the new checkpoint intact, never a
 * torn one. {@link #open} then truncates {@code ctx-ranges.bin} back to {@link
 * Checkpoint#recordCount()} records — undoing a record whose data write landed but whose checkpoint
 * commit did not (the one window a crash can still leave inconsistent), exactly the "truncate to
 * the checkpoint on open" contract the frozen interface's class Javadoc states.
 *
 * <h2>{@link ImmutableDigestCache}-style empty-range gap</h2>
 *
 * <p>The frozen interface's only mutator is {@link #append(long, byte[])}: there is no API to
 * advance {@link #settledEnd()} past a window this store determined to be empty without recording
 * anything for it (draft §5.3 skips empty ranges; upstream does the same, {@code
 * block_ranges_importer.rs:127-129} @ {@code 3f6cb73f}). This implementation's {@link #append}
 * always sets {@code settledEnd = start + BLOCK_RANGE_LENGTH}, so a gap between two appended {@code
 * start}s is legal (per the interface's own append contract — {@code start} need only be strictly
 * ascending) and is implicitly "determined empty" the moment the next non-empty range is appended.
 * The one case this cannot express is a <em>currently open, still-unsettled, run of trailing empty
 * windows with no later non-empty window yet to anchor them</em>: a writer in that state has
 * nothing to call {@link #append} with, so {@link #settledEnd()} legitimately lags the writer's own
 * scan position until the next non-empty range is appended (or the writer re-derives its own resume
 * point by re-scanning the gap, exactly as upstream's own resume logic does — see the frozen
 * interface's {@link Checkpoint#settledEnd} Javadoc). A future writer that needs to persist "empty
 * through block N" without an accompanying record is an additive extension (a new method on this
 * concrete class), not a change to the frozen v1 format — <b>flagged for the S2 owner</b> rather
 * than added speculatively here, since no MW3 gate exercises it (mainnet CTx ranges in the gated
 * windows are all non-empty) and the frozen interface itself has no such method.
 */
final class TxRangeRootStoreFile implements TxRangeRootStore, AutoCloseable {

  private static final String DATA_FILE = "ctx-ranges.bin";
  private static final String CHECKPOINT_FILE = "ctx-ranges.ckpt";

  private final java.nio.channels.FileChannel data;
  private final Path checkpointPath;
  private final int networkMagic;

  // In-memory mirror of the checkpoint, advanced only after a successful checkpoint commit.
  private long recordCount;
  private long settledEnd;
  private final Deque<Peak> peaks;

  private TxRangeRootStoreFile(
      java.nio.channels.FileChannel data,
      Path checkpointPath,
      int networkMagic,
      long recordCount,
      long settledEnd,
      List<Peak> initialPeaks) {
    this.data = data;
    this.checkpointPath = checkpointPath;
    this.networkMagic = networkMagic;
    this.recordCount = recordCount;
    this.settledEnd = settledEnd;
    this.peaks = new ArrayDeque<>(initialPeaks);
  }

  /**
   * Open the store under {@code dir} (created if missing), creating a fresh empty store the first
   * time. {@code networkMagic} is checked against an existing store's header (a store from the
   * wrong network must never be read as if it were another's — {@link Header#networkMagic()}'s
   * contract) and stamped into a freshly created one.
   *
   * @throws IOException on any I/O failure, a header/checkpoint that fails to validate (bad magic,
   *     wrong version, wrong {@code networkMagic}, a checkpoint CRC mismatch), or a data file
   *     shorter than its own checkpoint claims (impossible under this class's own write order, so
   *     this signals external corruption) — deliberately loud rather than silently discarding
   *     history: unlike a missing or not-yet-settled range (an ordinary {@code *_UNAVAILABLE}),
   *     corruption here is an operator event. A caller that wants the S0 fail-safe placeholder
   *     instead falls back to {@link TxRangeRootStore#unavailable()} itself.
   */
  static TxRangeRootStoreFile open(Path dir, int networkMagic) throws IOException {
    Files.createDirectories(dir);
    Path dataPath = dir.resolve(DATA_FILE);
    Path checkpointPath = dir.resolve(CHECKPOINT_FILE);
    boolean fresh = !Files.exists(dataPath);
    java.nio.channels.FileChannel data =
        java.nio.channels.FileChannel.open(
            dataPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    try {
      if (fresh) {
        Header header =
            new Header(networkMagic, BLOCK_RANGE_LENGTH, LEAF_KIND_CARDANO_TRANSACTIONS);
        writeFully(data, 0, header.encode());
        data.force(true);
        Checkpoint empty = new Checkpoint(0, 0, List.of());
        atomicWriteCheckpoint(checkpointPath, empty);
        return new TxRangeRootStoreFile(data, checkpointPath, networkMagic, 0, 0, List.of());
      }
      byte[] headerBytes = readFully(data, 0, HEADER_SIZE);
      Header header =
          Header.decode(headerBytes); // throws on bad magic/version/blockRangeLength/leafKind
      if (header.networkMagic() != networkMagic) {
        throw new IOException(
            "ctx-ranges.bin: networkMagic "
                + header.networkMagic()
                + " != expected "
                + networkMagic
                + " (a store from the wrong network must never be read as this one's)");
      }
      if (!Files.exists(checkpointPath)) {
        throw new IOException(
            "ctx-ranges.ckpt is missing but ctx-ranges.bin exists — cannot recover settledEnd/peaks"
                + " safely (see TxRangeRootStoreFile#open's Javadoc)");
      }
      byte[] checkpointBytes = Files.readAllBytes(checkpointPath);
      Checkpoint checkpoint;
      try {
        checkpoint =
            Checkpoint.decode(checkpointBytes); // throws IllegalArgumentException on bad CRC
      } catch (IllegalArgumentException e) {
        throw new IOException("ctx-ranges.ckpt failed to validate: " + e.getMessage(), e);
      }
      long expectedLength = HEADER_SIZE + checkpoint.recordCount() * (long) RECORD_SIZE;
      long actualLength = data.size();
      if (actualLength < expectedLength) {
        throw new IOException(
            "ctx-ranges.bin is shorter ("
                + actualLength
                + " bytes) than its own checkpoint claims ("
                + expectedLength
                + " bytes for "
                + checkpoint.recordCount()
                + " records) — external corruption, not an ordinary torn-write crash");
      }
      if (actualLength > expectedLength) {
        // Truncate-to-checkpoint on open (frozen interface's class Javadoc): a record's data bytes
        // landed and were fsynced, but the crash happened before this store committed the matching
        // checkpoint. Discard the uncommitted tail rather than guess at its validity.
        data.truncate(expectedLength);
        data.force(true);
      }
      return new TxRangeRootStoreFile(
          data,
          checkpointPath,
          networkMagic,
          checkpoint.recordCount(),
          checkpoint.settledEnd(),
          checkpoint.peaks());
    } catch (IOException | RuntimeException e) {
      try {
        data.close();
      } catch (IOException closeFailure) {
        e.addSuppressed(closeFailure);
      }
      throw e;
    }
  }

  @Override
  public synchronized void append(long start, byte[] root) throws IOException {
    if (root == null || root.length != HASH_SIZE) {
      throw new IllegalArgumentException(
          "range root must be "
              + HASH_SIZE
              + " bytes, got "
              + (root == null ? "null" : root.length));
    }
    if (recordCount > 0) {
      long lastStart = lastAppendedStart();
      if (start <= lastStart) {
        throw new IllegalArgumentException(
            "append is ascending-only: start " + start + " <= last appended start " + lastStart);
      }
    }
    RangeRoot record = new RangeRoot(start, root); // validates start>=0, root length, clones root
    long offset = HEADER_SIZE + recordCount * (long) RECORD_SIZE;
    writeFully(data, offset, record.encode());
    data.force(true); // the record's bytes are durable before anything observes recordCount+1

    // Advance the in-memory peaks exactly like MithrilMmr's own append-merge loop, but over this
    // store's own Peak record (height, root) rather than MithrilMmr's private one — see the frozen
    // interface's class Javadoc for why this duplicates rather than reuses MithrilMmr's algorithm
    // (S0 round-4/5 flagged MithrilMmr's incremental-append seam as an unresolved ownership
    // question for S1; MW3's task scope is this file plus VolatileTxTail/CtxMessageBuilder/CtxArm
    // only, so this implementation does not touch MithrilMmr.java).
    byte[] mapLeaf = mapLeaf(start, root);
    mergeLeaf(peaks, mapLeaf);
    recordCount++;
    settledEnd = start + BLOCK_RANGE_LENGTH;
    atomicWriteCheckpoint(
        checkpointPath, new Checkpoint(recordCount, settledEnd, List.copyOf(peaks)));
  }

  @Override
  public synchronized List<Peak> peaks() {
    return List.copyOf(peaks);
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
    Deque<Peak> working = new ArrayDeque<>(peaks);
    long expectedNext =
        settledEnd; // the first still-open window's start (frozen interface: >=, not >)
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
      if (r.start() < expectedNext) {
        throw new IllegalArgumentException(
            "rootWithTail: tail element start "
                + r.start()
                + " is out of order or duplicates a prior tail element (expected >= "
                + expectedNext
                + ")");
      }
      mergeLeaf(working, mapLeaf(r.start(), r.root()));
      expectedNext = r.start() + BLOCK_RANGE_LENGTH;
    }
    if (working.isEmpty()) {
      throw new IllegalStateException(
          "rootWithTail: no settled ranges and an empty tail — no root");
    }
    return bagPeaks(working);
  }

  @Override
  public synchronized List<Peak> rebuildPeaksAt(long prefixEnd) {
    // Re-fold from the start: cheap even at mainnet scale (M5: "≤927k leaves, seconds"). Reads the
    // persisted records directly rather than trusting any later-truncated in-memory state, so a
    // caller can verify an arbitrary past certificate independently of this instance's current
    // position.
    try {
      Deque<Peak> rebuilt = new ArrayDeque<>();
      for (long i = 0; i < recordCount; i++) {
        long offset = HEADER_SIZE + i * (long) RECORD_SIZE;
        RangeRoot r = RangeRoot.decode(readFully(data, offset, RECORD_SIZE));
        if (r.start() >= prefixEnd) {
          break; // records are ascending by start — nothing further can satisfy start < prefixEnd
        }
        mergeLeaf(rebuilt, mapLeaf(r.start(), r.root()));
      }
      return List.copyOf(rebuilt);
    } catch (IOException e) {
      throw new java.io.UncheckedIOException("rebuildPeaksAt: failed to re-read ctx-ranges.bin", e);
    }
  }

  @Override
  public void close() throws IOException {
    data.close();
  }

  // ---- internals --------------------------------------------------------------------------

  private long lastAppendedStart() throws IOException {
    long offset = HEADER_SIZE + (recordCount - 1) * (long) RECORD_SIZE;
    return RangeRoot.decode(readFully(data, offset, RECORD_SIZE)).start();
  }

  /** {@code Blake2s256(ASCII "{start}-{end}" ‖ root)} — the master-map leaf (class Javadoc). */
  private static byte[] mapLeaf(long start, byte[] root) {
    String key = start + "-" + (start + BLOCK_RANGE_LENGTH);
    return Blake2s.hash256(key.getBytes(StandardCharsets.US_ASCII), root);
  }

  /** The equal-height peak merge, identical in shape to {@link MithrilMmr#computeRoot}'s loop. */
  private static void mergeLeaf(Deque<Peak> peaks, byte[] leafNode) {
    Peak cur = new Peak(0, leafNode);
    while (!peaks.isEmpty() && peaks.peekLast().height() == cur.height()) {
      Peak left = peaks.removeLast();
      cur = new Peak(cur.height() + 1, Blake2s.hash256(left.root(), cur.root()));
    }
    peaks.addLast(cur);
  }

  /** Bag the given peaks (left-to-right) right-to-left as {@code Blake2s256(right || left)}. */
  private static byte[] bagPeaks(Deque<Peak> peaksToBag) {
    if (peaksToBag.size() == 1) {
      return peaksToBag.peekFirst().root();
    }
    Deque<byte[]> bag = new ArrayDeque<>();
    for (Peak p : peaksToBag) {
      bag.addLast(p.root());
    }
    while (bag.size() > 1) {
      byte[] right = bag.removeLast();
      byte[] left = bag.removeLast();
      bag.addLast(Blake2s.hash256(right, left));
    }
    return bag.removeLast();
  }

  private static void writeFully(java.nio.channels.FileChannel ch, long offset, byte[] bytes)
      throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(bytes);
    long pos = offset;
    while (buf.hasRemaining()) {
      pos += ch.write(buf, pos);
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
    Path tmp = checkpointPath.resolveSibling(checkpointPath.getFileName() + ".tmp");
    try (java.nio.channels.FileChannel tmpChannel =
        java.nio.channels.FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      writeFully(tmpChannel, 0, checkpoint.encode());
      tmpChannel.force(true);
    }
    Files.move(
        tmp, checkpointPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
  }
}
