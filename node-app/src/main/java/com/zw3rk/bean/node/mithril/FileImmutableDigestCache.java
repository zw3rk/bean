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

import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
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
 * freeze S0 I3). Implements the v1 wire format the interface fixes: {@link
 * ImmutableDigestCache.Header} + {@link ImmutableDigestCache.Trio} records in {@code
 * cdb-digests.bin}, and the frozen {@link ImmutableDigestCache.IntegritySidecar} in {@code
 * cdb-digests.bin.crc} (plan §8 item 4: whole-region CRC32, checked on open, fail-closed).
 *
 * <h2>Write order (the interface's rule)</h2>
 *
 * Per {@link #append}: (1) the trio record, {@code force}d; (2) the sidecar, temp file + {@code
 * force} + atomic rename; (3) the header's stored count. A crash after (1) leaves at most one
 * uncommitted trio past the sidecar's count; a crash after (2) leaves the header one behind the
 * sidecar. Both open normally, because the sidecar's count is authoritative. {@link #appendAll}
 * (package-private bulk seed) writes all its records, then the sidecar, then the header; a crash
 * inside it leaves the header and sidecar at the old count with k uncommitted records past it,
 * which open ignores (WARNING) and the next append overwrites. The committed prefix is never
 * touched by a crash, which matters on a snapshot-booted node whose backfilled prefix cannot be
 * rebuilt from its own store.
 *
 * <h2>Open never self-heals</h2>
 *
 * {@link #open} throws (and rewrites nothing) when the sidecar is missing while data exists, fails
 * its self-CRC, the data file holds fewer complete trios than the sidecar commits, the CRC over the
 * committed prefix disagrees, or the header count exceeds the sidecar's by more than one. The only
 * recovery is the explicit, logged {@link #rebuild}.
 *
 * <h2>Interrupts</h2>
 *
 * All I/O goes through a {@link FileChannel}, which is closed by an interrupt delivered while the
 * thread is inside read/write/force ({@link ClosedByInterruptException}); every later call on this
 * instance then fails. Never interrupt a signer tick that may be in cache I/O (bound the tick's
 * work with {@link IncrementalTrioDigester#extend(ImmutableDb, ImmutableDigestCache, long)}
 * instead). After such a failure the instance is dead: the error says so, and the recovery is to
 * {@link #open} a new instance (the on-disk state is intact: the write order above commits only
 * whole records).
 *
 * <p>Not thread-safe beyond a single writer: every method synchronizes on this instance, which is
 * enough for the one signer-loop thread that owns a given node's cache (plan §5 S2 "every entity on
 * the existing per-tick isolation") but does not make concurrent use from two processes safe.
 */
public final class FileImmutableDigestCache implements ImmutableDigestCache, AutoCloseable {

  private static final System.Logger LOG =
      System.getLogger(FileImmutableDigestCache.class.getName());
  private static final String BIN_FILE_NAME = "cdb-digests.bin";
  private static final String SIDECAR_FILE_NAME = "cdb-digests.bin.crc";

  private final FileChannel channel;
  private final Path sidecarPath;
  private final int networkMagic;
  private CRC32 runningCrc; // over trio records [0, contiguousFrom0) in append order
  private long contiguousFrom0;
  // PERF-ALLOC-S2-06: a 1-entry cache over the last merkleRoot answer. Signing ticks re-request
  // the same root every tick while appends/rollbacks are rare, so the cache turns the per-tick
  // re-read of every trio into an O(1) hit. Invalidated on any mutation. The cached bytes are
  // cloned on the way out, so callers never alias the cached array.
  private long cachedMerkleUpTo = -1;
  private byte[] cachedMerkleRoot;

  private FileImmutableDigestCache(
      FileChannel channel,
      Path sidecarPath,
      int networkMagic,
      long contiguousFrom0,
      CRC32 runningCrc) {
    this.channel = channel;
    this.sidecarPath = sidecarPath;
    this.networkMagic = networkMagic;
    this.contiguousFrom0 = contiguousFrom0;
    this.runningCrc = runningCrc;
  }

  /**
   * Open (creating if absent) the {@code cdb-digests.bin}/{@code cdb-digests.bin.crc} pair under
   * {@code mithrilDir} (the caller's {@code <db>/mithril/} directory). {@code networkMagic} must
   * match an existing store's header exactly.
   *
   * <p>A directory with no data file, or a data file holding no data (shorter than a header, or a
   * header with count 0 and no complete trio) and <b>no sidecar</b>, is a fresh cache: that is what
   * a crash inside the first creation leaves. Anything else is verified, and refused on any
   * disagreement (class javadoc).
   *
   * @throws IOException on any I/O failure, an existing header's {@code networkMagic} differing, or
   *     any integrity refusal (no file is modified in that case)
   */
  public static FileImmutableDigestCache open(Path mithrilDir, int networkMagic)
      throws IOException {
    Files.createDirectories(mithrilDir);
    Path binPath = mithrilDir.resolve(BIN_FILE_NAME);
    Path sidecarPath = mithrilDir.resolve(SIDECAR_FILE_NAME);
    boolean sidecarExists = Files.exists(sidecarPath);
    if (!sidecarExists && (!Files.exists(binPath) || Files.size(binPath) < HEADER_SIZE)) {
      return create(binPath, sidecarPath, networkMagic);
    }
    if (!Files.exists(binPath)) {
      throw refuse(binPath, "is missing but " + SIDECAR_FILE_NAME + " exists");
    }
    FileChannel channel =
        FileChannel.open(binPath, StandardOpenOption.READ, StandardOpenOption.WRITE);
    try {
      long fileSize = channel.size();
      if (fileSize < HEADER_SIZE) {
        throw refuse(binPath, "is shorter than its header but " + SIDECAR_FILE_NAME + " exists");
      }
      Header header;
      try {
        header = readHeader(channel);
      } catch (IllegalArgumentException e) {
        throw refuse(binPath, "has an unreadable header: " + e.getMessage());
      }
      if (header.networkMagic() != networkMagic) {
        throw new IOException(
            BIN_FILE_NAME
                + ": networkMagic "
                + header.networkMagic()
                + " != requested "
                + networkMagic);
      }
      long physicalCount = (fileSize - HEADER_SIZE) / CHUNK_RECORD_SIZE;
      if (!sidecarExists) {
        if (header.contiguousFrom0() == 0 && physicalCount == 0) {
          channel.close();
          return create(binPath, sidecarPath, networkMagic); // crash between header and sidecar
        }
        throw refuse(binPath, SIDECAR_FILE_NAME + " is missing but the file holds data");
      }
      IntegritySidecar sidecar;
      try {
        sidecar = IntegritySidecar.decode(Files.readAllBytes(sidecarPath));
      } catch (IllegalArgumentException e) {
        throw refuse(sidecarPath, "is corrupt: " + e.getMessage());
      }
      long committed = sidecar.contiguousFrom0();
      if (physicalCount < committed) {
        throw refuse(
            binPath,
            "holds " + physicalCount + " complete trios but the sidecar committed " + committed);
      }
      if (header.contiguousFrom0() > committed + 1) {
        throw refuse(
            binPath,
            "header count "
                + header.contiguousFrom0()
                + " exceeds the sidecar's "
                + committed
                + " by more than one");
      }
      CRC32 crc = regionCrc(channel, committed);
      if ((int) crc.getValue() != sidecar.dataRegionCrc32()) {
        throw refuse(binPath, "committed region [0," + committed + ") fails its CRC32");
      }
      long tailBytes = fileSize - HEADER_SIZE - committed * (long) CHUNK_RECORD_SIZE;
      if (tailBytes > 0 || header.contiguousFrom0() > committed) {
        LOG.log(
            System.Logger.Level.WARNING,
            "mithril: "
                + BIN_FILE_NAME
                + " holds "
                + tailBytes
                + " uncommitted bytes past the committed count "
                + committed
                + " (an interrupted append); ignoring them, the next append overwrites"
                + " them");
      }
      return new FileImmutableDigestCache(channel, sidecarPath, networkMagic, committed, crc);
    } catch (IOException | RuntimeException e) {
      channel.close();
      throw e;
    }
  }

  private static FileImmutableDigestCache create(Path binPath, Path sidecarPath, int networkMagic)
      throws IOException {
    FileChannel channel =
        FileChannel.open(
            binPath,
            StandardOpenOption.CREATE,
            StandardOpenOption.READ,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING);
    try {
      writeHeader(channel, networkMagic, 0);
      channel.force(true);
      FileImmutableDigestCache cache =
          new FileImmutableDigestCache(channel, sidecarPath, networkMagic, 0, new CRC32());
      cache.writeSidecar();
      return cache;
    } catch (IOException | RuntimeException e) {
      channel.close();
      throw e;
    }
  }

  /**
   * The explicit recovery after {@link #open} refuses (interface javadoc "Explicit rebuild"; never
   * called automatically). Re-hashes chunks {@code [0, count)} from {@code db} through {@code
   * digester} into a scratch cache, and only when that holds at least {@code count} chunks replaces
   * {@code cdb-digests.bin} and its sidecar. The old files are not touched until then.
   *
   * <p><b>Cost:</b> every immutable file in the range is re-read and re-hashed; on a from-genesis
   * mainnet store that is 232.8 GB (H2). Logged at WARNING before it starts.
   *
   * @param count how many chunks the refused cache claimed (the caller knows it from the chain
   *     tip's beacon or from the old sidecar)
   * @throws IOException if {@code db} cannot reconstruct all of {@code [0, count)} (a
   *     snapshot-booted node: recovery there is a re-copy of the backfilled store), or on I/O
   *     failure
   */
  public static FileImmutableDigestCache rebuild(
      Path mithrilDir,
      int networkMagic,
      ImmutableDb db,
      IncrementalTrioDigester digester,
      long count)
      throws IOException {
    LOG.log(
        System.Logger.Level.WARNING,
        "mithril: explicit rebuild of "
            + BIN_FILE_NAME
            + ": re-hashing chunks [0,"
            + count
            + ") from the chain store (every immutable file is re-read; 232.8 GB on a mainnet"
            + " store)");
    Files.createDirectories(mithrilDir);
    Path scratch = mithrilDir.resolve("rebuild.tmp");
    // ZD193: a scratch cache left by an interrupted rebuild is RESUMED when it validates (open
    // checks magic, CRC and sidecar), not deleted: the expensive part is the re-hash, and a crash
    // between the two publishing moves below must not cost a second 232.8-GB-class pass.
    boolean keepScratch = false;
    try {
      long built;
      FileImmutableDigestCache opened;
      try {
        opened = open(scratch, networkMagic);
      } catch (IOException staleScratch) {
        deleteTree(scratch);
        opened = open(scratch, networkMagic);
      }
      // A resumed scratch must belong to THIS store (a respin keeps the network magic): re-hash
      // its first and last chunk from the db and refuse the scratch on any mismatch.
      long resumed = opened.contiguousFrom0();
      if (resumed > 0
          && !(digester.matches(db, opened, 0) && digester.matches(db, opened, resumed - 1))) {
        LOG.log(
            System.Logger.Level.WARNING,
            "mithril: leftover rebuild scratch does not match the chain store; discarding it");
        opened.close();
        deleteTree(scratch);
        opened = open(scratch, networkMagic);
      }
      try (FileImmutableDigestCache fresh = opened) {
        digester.extend(db, fresh);
        built = fresh.contiguousFrom0();
      }
      if (built < count) {
        throw new IOException(
            "cannot rebuild "
                + BIN_FILE_NAME
                + ": the chain store reconstructs only "
                + built
                + " of the "
                + count
                + " chunks the cache claimed (it does not hold the history, e.g. a snapshot-booted"
                + " node). Recovery is a re-copy of the backfilled store. The existing files were"
                + " not modified.");
      }
      keepScratch = true; // complete and sufficient from here on
      // Copy (not move) so the finished scratch survives until BOTH files are in place; a crash
      // in between leaves a refusing pair and a complete scratch that the next rebuild reuses.
      Path binNew = mithrilDir.resolve(BIN_FILE_NAME + ".new");
      Path sidecarNew = mithrilDir.resolve(SIDECAR_FILE_NAME + ".new");
      Files.copy(
          scratch.resolve(BIN_FILE_NAME), binNew, StandardCopyOption.REPLACE_EXISTING);
      Files.copy(
          scratch.resolve(SIDECAR_FILE_NAME), sidecarNew, StandardCopyOption.REPLACE_EXISTING);
      // Durable BEFORE the rename and before the scratch goes: a power loss must never leave a
      // torn published file with the only good copy already deleted.
      forceFile(binNew);
      forceFile(sidecarNew);
      TxRangeRootStoreFile.fsyncDirectory(mithrilDir.toAbsolutePath());
      Files.move(
          binNew,
          mithrilDir.resolve(BIN_FILE_NAME),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
      Files.move(
          sidecarNew,
          mithrilDir.resolve(SIDECAR_FILE_NAME),
          StandardCopyOption.ATOMIC_MOVE,
          StandardCopyOption.REPLACE_EXISTING);
      TxRangeRootStoreFile.fsyncDirectory(mithrilDir.toAbsolutePath());
      keepScratch = false;
    } finally {
      // Keep a finished scratch when publishing was interrupted; drop it once published or when
      // the store cannot hold the history (nothing reusable then).
      if (!keepScratch) {
        deleteTree(scratch);
      }
    }
    return open(mithrilDir, networkMagic);
  }

  private static void forceFile(Path file) throws IOException {
    try (FileChannel ch = FileChannel.open(file, StandardOpenOption.WRITE)) {
      ch.force(true);
    }
  }

  private static void deleteTree(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var files = Files.list(dir)) {
      for (Path f : (Iterable<Path>) files::iterator) {
        Files.deleteIfExists(f);
      }
    }
    Files.deleteIfExists(dir);
  }

  private static IOException refuse(Path file, String why) {
    return new IOException(
        "refusing to open the CardanoDatabase digest cache: "
            + file.getFileName()
            + " "
            + why
            + ". No file was modified. Recovery is the explicit"
            + " FileImmutableDigestCache.rebuild, which re-hashes from the chain store; if the"
            + " store no longer holds the history (snapshot-booted node), re-copy the backfilled"
            + " store.");
  }

  /** CRC32 over the data region {@code [0, count)}. */
  private static CRC32 regionCrc(FileChannel channel, long count) throws IOException {
    CRC32 crc = new CRC32();
    byte[] buf = new byte[8192];
    long remaining = count * (long) CHUNK_RECORD_SIZE;
    long offset = HEADER_SIZE;
    while (remaining > 0) {
      int n = (int) Math.min(buf.length, remaining);
      readFully(channel, offset, buf, n);
      crc.update(buf, 0, n);
      offset += n;
      remaining -= n;
    }
    return crc;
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
    force();

    runningCrc.update(record);
    contiguousFrom0 = chunkNo + 1;
    try {
      writeSidecar();
    } catch (IOException | RuntimeException e) {
      rollbackTo(chunkNo, e); // keep contiguousFrom0() == the sidecar's committed count
      throw e;
    }
    writeHeader(channel, networkMagic, contiguousFrom0);
    force();
    cachedMerkleRoot = null; // append committed new trios
  }

  /**
   * Restore the in-memory count and CRC to the committed prefix {@code [0, count)} after a failed
   * sidecar write ({@link CRC32} is not restorable, so recompute it from the data region; the
   * uncommitted record past {@code count} is ignored by open and overwritten by the next append).
   */
  private void rollbackTo(long count, Exception cause) {
    try {
      runningCrc = regionCrc(channel, count);
      contiguousFrom0 = count;
    } catch (IOException e) {
      cause.addSuppressed(e); // channel unusable too; the caller sees the original failure
    }
    cachedMerkleRoot = null;
  }

  @Override
  public synchronized long contiguousFrom0() {
    return contiguousFrom0;
  }

  /**
   * Append every trio in {@code trios}, in order, starting at the cache's current {@link
   * #contiguousFrom0()}, with exactly ONE {@code force}/sidecar-write/header-rewrite at the end
   * instead of one per record (round-2 review finding, Low: a real-mainnet-digest-list seeding gate
   * appending 9,234+ trios one at a time via {@link #append} each pays three {@code force(true)}
   * calls plus an atomic sidecar rename — tens of seconds to a few minutes added to every {@code
   * node-app:test} run for what is otherwise a pure format round-trip).
   *
   * <p><b>Package-private, bulk-seed only — not a production durability trade-off.</b> Production
   * code (the live signer path) only ever appends one newly-sealed chunk at a time ({@link
   * IncrementalTrioDigester}) and must keep using {@link #append}, whose crash window is one
   * record. A crash mid-{@code appendAll} call loses every record this call wrote (they sit
   * uncommitted past the sidecar and are ignored, class javadoc) — acceptable only for seeding a
   * cache from an already-trusted, re-derivable source (a test fixture, or an off-box backfill run
   * that can simply restart).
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
    force();
    long committed = contiguousFrom0;
    contiguousFrom0 = chunkNo;
    try {
      writeSidecar();
    } catch (IOException | RuntimeException e) {
      rollbackTo(committed, e);
      throw e;
    }
    writeHeader(channel, networkMagic, chunkNo);
    force();
    cachedMerkleRoot = null; // appendAll committed new trios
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
    if (cachedMerkleRoot != null && cachedMerkleUpTo == upTo) {
      return cachedMerkleRoot.clone();
    }
    List<byte[]> leaves = new ArrayList<>((int) ((upTo + 1) * 3));
    try {
      for (long chunkNo = 0; chunkNo <= upTo; chunkNo++) {
        leaves.addAll(readTrio(chunkNo).leaves());
      }
    } catch (IOException e) {
      throw new UncheckedCacheIOException("failed reading trios for merkleRoot(" + upTo + ")", e);
    }
    byte[] root = MithrilMmr.computeRoot(leaves);
    cachedMerkleUpTo = upTo;
    cachedMerkleRoot = root.clone();
    return root;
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

  private void writeSidecar() throws IOException {
    byte[] bytes = new IntegritySidecar(contiguousFrom0, (int) runningCrc.getValue()).encode();
    Path tmp = sidecarPath.resolveSibling(SIDECAR_FILE_NAME + ".tmp");
    try (FileChannel tmpChannel =
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      writeFully(tmpChannel, 0, bytes);
      tmpChannel.force(true);
    }
    Files.move(
        tmp, sidecarPath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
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

  private void force() throws IOException {
    try {
      channel.force(true);
    } catch (ClosedChannelException e) {
      throw closed(e);
    }
  }

  /** A closed channel is permanent: name the cause and the recovery instead of a bare message. */
  private static IOException closed(ClosedChannelException e) {
    return new IOException(
        BIN_FILE_NAME
            + ": channel is closed ("
            + (e instanceof ClosedByInterruptException
                ? "the thread was interrupted during cache I/O"
                : "the cache was closed")
            + "); this instance is unusable, reopen the cache via FileImmutableDigestCache.open",
        e);
  }

  private static void writeFully(FileChannel channel, long offset, byte[] bytes)
      throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(bytes);
    long pos = offset;
    try {
      while (buf.hasRemaining()) {
        pos += channel.write(buf, pos);
      }
    } catch (ClosedChannelException e) {
      throw closed(e);
    }
  }

  private static void readFully(FileChannel channel, long offset, byte[] into) throws IOException {
    readFully(channel, offset, into, into.length);
  }

  private static void readFully(FileChannel channel, long offset, byte[] into, int length)
      throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(into, 0, length);
    long pos = offset;
    try {
      while (buf.hasRemaining()) {
        int n = channel.read(buf, pos);
        if (n < 0) {
          throw new IOException("unexpected EOF reading " + BIN_FILE_NAME + " at offset " + pos);
        }
        pos += n;
      }
    } catch (ClosedChannelException e) {
      throw closed(e);
    }
  }

  /** Wraps an {@link IOException} hit inside a method the interface declares as non-throwing. */
  static final class UncheckedCacheIOException extends RuntimeException {
    UncheckedCacheIOException(String message, IOException cause) {
      super(message, cause);
    }
  }
}
