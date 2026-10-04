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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.zip.CRC32;

/**
 * The real {@code cdb-digests.bin}-backed {@link ImmutableDigestCache} (plan §5 S1 MW5; interface
 * freeze S0 I3). Implements the v1 wire format the interface already fixes (header + {@link
 * ImmutableDigestCache.Trio} records via {@link ImmutableDigestCache.Header#encode()}/{@link
 * ImmutableDigestCache.Header#decode}, {@link ImmutableDigestCache.Trio#encode()}/{@link
 * ImmutableDigestCache.Trio#decode}), and never serves a digest this implementation has not itself
 * verified is intact (H2: the whole point of this cache is that a signing attempt can trust it
 * without re-hashing history).
 *
 * <h2>Integrity (REVIEW round-4, {@link ImmutableDigestCache}'s javadoc "no integrity check")</h2>
 *
 * The interface's frozen {@code cdb-digests.bin} header/record layout has no spare field for a
 * checksum, so this implementation picks option (a) from that javadoc — "add its own checksum over
 * the data region... in a versioned successor format" — as a second, implementation-private file,
 * {@code cdb-digests.ckpt}, rather than growing the interface-frozen format: a magic, the trusted
 * record count, and a CRC32 (IEEE, {@link CRC32}) over every trio record {@code [0, count)},
 * written after every {@link #append}. On {@link #open}, a record is trusted only if the
 * checkpoint's CRC recomputes over the bytes actually on disk; any mismatch (or a missing/malformed
 * checkpoint) is treated as "nothing cached" — this cache's {@link #contiguousFrom0()} resets to
 * the last point the checkpoint can prove intact, never to a count it cannot verify (fail-closed,
 * matching H2 "never recompute per tick" by instead never silently trusting a possibly-corrupt
 * digest). The file is truncated to that trusted boundary at open so a stale, unverifiable tail
 * never lingers.
 *
 * <p>Write order per {@link #append}: (1) the new 96-byte trio record, {@code force}d; (2) the
 * header's {@link ImmutableDigestCache.Header#contiguousFrom0()} field, rewritten whole via {@link
 * ImmutableDigestCache.Header#encode()} and {@code force}d; (3) the checkpoint, written to a temp
 * file and atomically renamed into place. A crash between any two steps leaves the checkpoint (the
 * source of truth this class reads back) pointing at the last fully-written, CRC-proven prefix: a
 * crash before (3) simply means the new record is re-appended at the same offset next time, a crash
 * before (2) is indistinguishable from a crash before (1) to a reader of the header, and {@link
 * #open} already ignores whatever the header's count claims beyond what the checkpoint CRC can
 * prove.
 *
 * <p>Not thread-safe beyond a single writer: every method synchronizes on this instance, which is
 * enough for the one signer-loop thread that owns a given node's cache (plan §5 S2 "every entity on
 * the existing per-tick isolation") but does not make concurrent use from two processes safe.
 */
public final class FileImmutableDigestCache implements ImmutableDigestCache, AutoCloseable {

  private static final byte[] CHECKPOINT_MAGIC = {'B', 'N', 'C', 'D', 'B', 'C', 'K', '1'};
  private static final int CHECKPOINT_SIZE = CHECKPOINT_MAGIC.length + 8 + 4; // magic+count+crc32
  private static final String BIN_FILE_NAME = "cdb-digests.bin";
  private static final String CHECKPOINT_FILE_NAME = "cdb-digests.ckpt";

  private final FileChannel channel;
  private final Path checkpointPath;
  private final int networkMagic;
  private final CRC32 runningCrc; // over trio records [0, contiguousFrom0) in append order
  private long contiguousFrom0;

  private FileImmutableDigestCache(
      FileChannel channel,
      Path checkpointPath,
      int networkMagic,
      long contiguousFrom0,
      CRC32 runningCrc) {
    this.channel = channel;
    this.checkpointPath = checkpointPath;
    this.networkMagic = networkMagic;
    this.contiguousFrom0 = contiguousFrom0;
    this.runningCrc = runningCrc;
  }

  /**
   * Open (creating if absent) the {@code cdb-digests.bin}/{@code cdb-digests.ckpt} pair under
   * {@code mithrilDir} (the caller's {@code <db>/mithril/} directory — this method does not append
   * a {@code "mithril"} segment itself, matching {@link BeaconLedger}'s "persisted under {@code
   * <db>/mithril/ledger}" convention of the caller owning that path). {@code networkMagic} must
   * match an existing store's header exactly (opening mainnet bytes as preprod, or vice versa, is a
   * configuration error, not recoverable data loss).
   *
   * @throws IOException on any I/O failure, or if an existing header's {@code networkMagic} differs
   */
  public static FileImmutableDigestCache open(Path mithrilDir, int networkMagic)
      throws IOException {
    Files.createDirectories(mithrilDir);
    Path binPath = mithrilDir.resolve(BIN_FILE_NAME);
    Path checkpointPath = mithrilDir.resolve(CHECKPOINT_FILE_NAME);
    boolean fresh = !Files.exists(binPath);
    FileChannel channel =
        FileChannel.open(
            binPath, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE);
    try {
      // Round-2 review finding (Low): a crash between this channel's CREATE and the very first
      // writeHeader below leaves a 0-byte (or otherwise shorter-than-a-header) file on disk.
      // `fresh`
      // above is decided purely by Files.exists, so a LATER open() of that same half-created file
      // would see "existing", try to readHeader() a full header out of fewer bytes than that needs,
      // and fail forever with "unexpected EOF" until someone deletes the file by hand — the
      // opposite
      // of this class's crash-safety claim. Treat it exactly like "no file at all" instead.
      if (!fresh && channel.size() < HEADER_SIZE) {
        fresh = true;
      }
      if (fresh) {
        writeHeader(channel, networkMagic, 0);
        channel.force(true);
        FileImmutableDigestCache cache =
            new FileImmutableDigestCache(channel, checkpointPath, networkMagic, 0, new CRC32());
        cache.writeCheckpoint();
        return cache;
      }
      Header header = readHeader(channel);
      if (header.networkMagic() != networkMagic) {
        throw new IOException(
            BIN_FILE_NAME
                + ": networkMagic "
                + header.networkMagic()
                + " != requested "
                + networkMagic);
      }
      long fileSize = channel.size();
      long physicalCount = Math.max(0, (fileSize - HEADER_SIZE) / CHUNK_RECORD_SIZE);
      long headerCount = Math.min(header.contiguousFrom0(), physicalCount);
      TrustedPrefix trusted = verifyCheckpoint(channel, checkpointPath, headerCount);
      FileImmutableDigestCache cache =
          new FileImmutableDigestCache(
              channel, checkpointPath, networkMagic, trusted.count(), trusted.crc());
      if (trusted.count() != header.contiguousFrom0()
          || physicalCount != header.contiguousFrom0()) {
        // Self-heal: drop whatever this open could not prove intact, so no later reader (including
        // a future open of this same file) can be fooled by an untrusted tail.
        cache.truncateAndRewriteHeader(trusted.count());
        cache.writeCheckpoint();
      }
      return cache;
    } catch (IOException | RuntimeException e) {
      channel.close();
      throw e;
    }
  }

  @Override
  public synchronized Optional<byte[]> digest(long fileNo, DigestKind kind) {
    if (fileNo < 0 || fileNo >= contiguousFrom0) {
      return Optional.empty();
    }
    try {
      Trio trio = readTrio(fileNo);
      return Optional.of(trio.digest(kind));
    } catch (IOException e) {
      throw new UncheckedCacheIOException("failed reading digest for file " + fileNo, e);
    }
  }

  @Override
  public synchronized void append(long chunkNo, Trio trio) throws IOException {
    if (chunkNo != contiguousFrom0) {
      throw new IllegalArgumentException(
          "append out of order: chunkNo "
              + chunkNo
              + " != contiguousFrom0() "
              + contiguousFrom0
              + " (appends must be sequential from the cache's current contiguous count)");
    }
    byte[] record = trio.encode();
    long offset = HEADER_SIZE + chunkNo * (long) CHUNK_RECORD_SIZE;
    writeFully(channel, offset, record);
    channel.force(true);

    long newCount = chunkNo + 1;
    writeHeader(channel, networkMagic, newCount);
    channel.force(true);

    runningCrc.update(record);
    contiguousFrom0 = newCount;
    writeCheckpoint();
  }

  @Override
  public synchronized long contiguousFrom0() {
    return contiguousFrom0;
  }

  /**
   * Append every trio in {@code trios}, in order, starting at the cache's current {@link
   * #contiguousFrom0()}, with exactly ONE {@code force}/header-rewrite/checkpoint-write at the end
   * instead of one per record (round-2 review finding, Low: a real-mainnet-digest-list seeding gate
   * appending 9,234+ trios one at a time via {@link #append} each pays three {@code force(true)}
   * calls plus an atomic checkpoint rename — tens of seconds to a few minutes added to every {@code
   * node-app:test} run for what is otherwise a pure format round-trip).
   *
   * <p><b>Package-private, bulk-seed only — not a production durability trade-off.</b> Production
   * code (the live signer path) only ever appends one newly-sealed chunk at a time ({@link
   * IncrementalTrioDigester}) and must keep using {@link #append}, whose crash window is one
   * record. A crash mid-{@code appendAll} call loses every record this call wrote, not just a torn
   * tail — acceptable only for seeding a cache from an already-trusted, re-derivable source (a test
   * fixture, or an off-box backfill run that can simply restart).
   */
  synchronized void appendAll(List<Trio> trios) throws IOException {
    if (trios.isEmpty()) {
      return;
    }
    long chunkNo = contiguousFrom0;
    for (Trio trio : trios) {
      byte[] record = trio.encode();
      long offset = HEADER_SIZE + chunkNo * (long) CHUNK_RECORD_SIZE;
      writeFully(channel, offset, record);
      runningCrc.update(record);
      chunkNo++;
    }
    channel.force(true);
    writeHeader(channel, networkMagic, chunkNo);
    channel.force(true);
    contiguousFrom0 = chunkNo;
    writeCheckpoint();
  }

  /**
   * The {@code CardanoDatabaseMerkleRoot} over every cached file {@code [0, upTo]} — upstream
   * {@code compute_merkle_tree} folds exactly this set, "every immutable file ≤ {@code
   * beacon.immutable_file_number}" ({@code
   * internal/cardano-node/mithril-cardano-node-internal-database/src/digesters/
   * cardano_immutable_digester.rs:119-141}, pinned Mithril commit {@code 3f6cb73f}, calling {@code
   * list_immutable_files_to_process} (same file, :144-151: {@code f.number <= up_to_file_number})
   * then {@code MKTree::new(&digests)} over one leaf per physical file — {@code .chunk}/{@code
   * .primary}/{@code .secondary} are three separate {@code ImmutableFile} entries, not one combined
   * leaf ({@code entities/immutable_file.rs:46-56}'s {@code ImmutableFile} struct is one {@code
   * path} per instance). {@link ImmutableDigestCache.Trio#leaves()} supplies each file number's
   * three leaves in {@code chunk, primary, secondary} order, matching {@code ImmutableFile}'s
   * {@code Ord} ({@code immutable_file.rs:192-195}, {@code number.cmp} then {@code path.cmp} — same
   * number, path order groups {@code .chunk < .primary < .secondary} lexically). This cache never
   * re-hashes them; it only ever reads what {@link #append} already stored.
   */
  @Override
  public synchronized byte[] merkleRoot(long upTo) {
    if (upTo < 0 || upTo >= contiguousFrom0) {
      throw new IllegalArgumentException(
          "merkleRoot(" + upTo + ") requires upTo < contiguousFrom0() (" + contiguousFrom0 + ")");
    }
    List<byte[]> leaves = new ArrayList<>();
    try {
      for (long chunkNo = 0; chunkNo <= upTo; chunkNo++) {
        leaves.addAll(readTrio(chunkNo).leaves());
      }
    } catch (IOException e) {
      throw new UncheckedCacheIOException("failed reading trios for merkleRoot(" + upTo + ")", e);
    }
    return MithrilMmr.computeRoot(leaves);
  }

  @Override
  public synchronized void close() throws IOException {
    channel.close();
  }

  // ---- internals ----------------------------------------------------------------------------

  private Trio readTrio(long chunkNo) throws IOException {
    long offset = HEADER_SIZE + chunkNo * (long) CHUNK_RECORD_SIZE;
    byte[] buf = new byte[CHUNK_RECORD_SIZE];
    readFully(channel, offset, buf);
    return Trio.decode(buf);
  }

  private void truncateAndRewriteHeader(long trustedCount) throws IOException {
    channel.truncate(HEADER_SIZE + trustedCount * (long) CHUNK_RECORD_SIZE);
    writeHeader(channel, networkMagic, trustedCount);
    channel.force(true);
  }

  private void writeCheckpoint() throws IOException {
    ByteBuffer buf = ByteBuffer.allocate(CHECKPOINT_SIZE).order(ByteOrder.BIG_ENDIAN);
    buf.put(CHECKPOINT_MAGIC);
    buf.putLong(contiguousFrom0);
    buf.putInt((int) runningCrc.getValue());
    Path tmp = checkpointPath.resolveSibling(CHECKPOINT_FILE_NAME + ".tmp");
    try (FileChannel tmpChannel =
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      writeFully(tmpChannel, 0, buf.array());
      tmpChannel.force(true);
    }
    Files.move(
        tmp, checkpointPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
  }

  /** The verified trusted prefix (count + the running CRC32 over exactly that prefix). */
  private record TrustedPrefix(long count, CRC32 crc) {}

  /**
   * Recompute the CRC32 over {@code [0, min(claimedCount, checkpoint.count))} and compare against
   * the checkpoint; anything that does not verify collapses to a trusted count of 0 (fail-closed —
   * see the class javadoc).
   */
  private static TrustedPrefix verifyCheckpoint(
      FileChannel channel, Path checkpointPath, long claimedCount) throws IOException {
    Optional<long[]> checkpoint = readCheckpoint(checkpointPath);
    if (checkpoint.isEmpty()) {
      return new TrustedPrefix(0, new CRC32());
    }
    long checkpointCount = checkpoint.get()[0];
    long expectedCrc = checkpoint.get()[1] & 0xFFFFFFFFL;
    if (checkpointCount < 0 || checkpointCount > claimedCount) {
      return new TrustedPrefix(0, new CRC32());
    }
    CRC32 crc = new CRC32();
    byte[] buf = new byte[8192];
    long remaining = checkpointCount * (long) CHUNK_RECORD_SIZE;
    long offset = HEADER_SIZE;
    while (remaining > 0) {
      int n = (int) Math.min(buf.length, remaining);
      readFully(channel, offset, buf, n);
      crc.update(buf, 0, n);
      offset += n;
      remaining -= n;
    }
    if (crc.getValue() != expectedCrc) {
      return new TrustedPrefix(0, new CRC32());
    }
    return new TrustedPrefix(checkpointCount, crc);
  }

  /** {@code Optional<{count, crc32}>}, empty if the checkpoint is absent or malformed. */
  private static Optional<long[]> readCheckpoint(Path checkpointPath) throws IOException {
    if (!Files.exists(checkpointPath)) {
      return Optional.empty();
    }
    byte[] bytes;
    try {
      bytes = Files.readAllBytes(checkpointPath);
    } catch (IOException e) {
      return Optional.empty(); // unreadable checkpoint is treated the same as a missing one
    }
    if (bytes.length != CHECKPOINT_SIZE) {
      return Optional.empty();
    }
    ByteBuffer buf = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN);
    byte[] magic = new byte[CHECKPOINT_MAGIC.length];
    buf.get(magic);
    if (!java.util.Arrays.equals(magic, CHECKPOINT_MAGIC)) {
      return Optional.empty();
    }
    long count = buf.getLong();
    int crc = buf.getInt();
    return Optional.of(new long[] {count, crc});
  }

  private static Header readHeader(FileChannel channel) throws IOException {
    byte[] buf = new byte[HEADER_SIZE];
    readFully(channel, 0, buf);
    return Header.decode(buf);
  }

  private static void writeHeader(FileChannel channel, int networkMagic, long contiguousFrom0)
      throws IOException {
    writeFully(channel, 0, new Header(networkMagic, contiguousFrom0).encode());
  }

  private static void writeFully(FileChannel channel, long offset, byte[] bytes)
      throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(bytes);
    long pos = offset;
    while (buf.hasRemaining()) {
      pos += channel.write(buf, pos);
    }
  }

  private static void readFully(FileChannel channel, long offset, byte[] into) throws IOException {
    readFully(channel, offset, into, into.length);
  }

  private static void readFully(FileChannel channel, long offset, byte[] into, int length)
      throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(into, 0, length);
    long pos = offset;
    while (buf.hasRemaining()) {
      int n = channel.read(buf, pos);
      if (n < 0) {
        throw new IOException("unexpected EOF reading " + BIN_FILE_NAME + " at offset " + pos);
      }
      pos += n;
    }
  }

  /** Wraps an {@link IOException} hit inside a method the interface declares as non-throwing. */
  static final class UncheckedCacheIOException extends RuntimeException {
    UncheckedCacheIOException(String message, IOException cause) {
      super(message, cause);
    }
  }
}
