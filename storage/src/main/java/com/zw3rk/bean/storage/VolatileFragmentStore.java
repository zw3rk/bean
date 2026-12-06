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

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.DigestInputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The on-disk sidecar for {@link ChainDb}'s <em>volatile</em> fragment — the ≤{@code k}
 * most-recent, still-rollback-able blocks that the async settler intentionally never drains to the
 * {@link ImmutableDb} (lode/research/consensus/fast-restart-rca.md, part 2).
 *
 * <p><b>Why it exists.</b> Before this, the volatile fragment lived in memory only and was
 * discarded on shutdown, so a restarted producer's chain store came back at the <em>settled</em>
 * tip ({@code live − k}) and the network follow re-fetched the whole last-{@code k} window over the
 * wire (~20 slots/s ⇒ ~36 min on mainnet). Persisting the fragment on close and reloading it on
 * open puts the chain store back at the <em>volatile</em> (pre-restart) tip, so the follow
 * re-fetches only the genuinely-new blocks minted during downtime, and {@link SettledSinkReplay}
 * folds the whole local chain — settled residue <em>and</em> volatile window — into the live UTxO/σ
 * at disk speed.
 *
 * <p><b>Format</b> (all big-endian, via {@link DataOutputStream}):
 *
 * <pre>
 *   u32 "BVF2" ‖ u32 2 ‖ sha256(payload) ‖ [u32 len ‖ len bytes] anchorHash ‖ u32 count
 *   count × { u64 blockNo ‖ u64 slotNo ‖ lenBytes hash ‖ lenBytes header ‖ lenBytes body }
 * </pre>
 *
 * <p>The reader also accepts the shipped BVF1 format, whose payload has the same bounded encoding
 * but follows its {@code "BVF1"}/version-1 header directly, without a checksum. A recovered BVF1
 * suffix still passes {@link ChainDb}'s caller-supplied block validator before any block is
 * published. New writes always use BVF2.
 *
 * <p>The {@code anchorHash} is the settled tip the fragment links onto (empty when the settled
 * store is empty). {@link ChainDb} validates it against the live settled tip on reload and refuses
 * a fragment that does not anchor there — so a stale sidecar (a wiped / swapped / advanced settled
 * store) is never grafted onto a different chain; it degrades to the prior network re-follow.
 *
 * <p><b>Trust.</b> This is plumbing over the node's own trusted local chain — not a network input —
 * so it is not a crypto/consensus dependency: a corrupt or truncated sidecar is treated as absent
 * (the reader returns {@link Optional#empty()}), never a hard failure. Correctness is
 * re-established by the follow (findIntersect + reorg reconciliation) regardless of what the
 * sidecar held.
 */
final class VolatileFragmentStore {

  /** {@code "BVF2"} — integrity-protected bean volatile fragment. */
  private static final int MAGIC_V2 = 0x42564632;

  private static final int VERSION_V2 = 2;
  private static final int MAGIC_V1 = 0x42564631;
  private static final int VERSION_V1 = 1;
  private static final int DIGEST_LEN = 32;
  private static final int HASH_LEN = 32;
  private static final long MAX_FILE_BYTES = 512L << 20;

  /** Upper bound on any single length field, so a corrupt file cannot drive an OOM allocation. */
  private static final int MAX_LEN = 100_000_000; // 100 MB — matches VolatileDb.MAX_BLOCK_LEN

  private VolatileFragmentStore() {}

  /**
   * A successfully-decoded sidecar: the settled tip the fragment anchors onto, and the volatile
   * blocks in chain order (oldest first).
   */
  record Loaded(byte[] anchorHash, List<StoredBlock> blocks) {}

  /**
   * Atomically (re)write the sidecar with {@code blocks} anchored at {@code anchorHash}. Writes a
   * temp file, fsyncs it, then {@link StandardCopyOption#ATOMIC_MOVE}s it over the target, so a
   * crash mid-write never leaves a half-written file the next open would see (the last good sidecar
   * survives). An empty {@code blocks} still writes a valid (count 0) file — the fragment was empty
   * at close, which reload honours as "nothing to resume".
   */
  static void write(Path file, byte[] anchorHash, List<StoredBlock> blocks) throws IOException {
    Path absolute = file.toAbsolutePath();
    Path parent = absolute.getParent();
    Files.createDirectories(parent);
    Path tmp = Files.createTempFile(parent, file.getFileName() + ".", ".tmp");
    try {
      MessageDigest digest = sha256();
      try (OutputStream raw =
          Files.newOutputStream(
              tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
        DataOutputStream header = new DataOutputStream(raw);
        header.writeInt(MAGIC_V2);
        header.writeInt(VERSION_V2);
        header.write(new byte[DIGEST_LEN]);
        header.flush();
        try (DataOutputStream out =
            new DataOutputStream(new BufferedOutputStream(new DigestOutputStream(raw, digest)))) {
          writeBytes(out, anchorHash);
          out.writeInt(blocks.size());
          for (StoredBlock b : blocks) {
            if (b.blockNo() < 0 || b.slotNo() < 0 || b.hash().length != HASH_LEN) {
              throw new IOException("invalid volatile fragment block identity");
            }
            out.writeLong(b.blockNo());
            out.writeLong(b.slotNo());
            writeBytes(out, b.hash());
            writeBytes(out, b.header());
            writeBytes(out, b.body());
          }
        }
      }
      try (FileChannel channel = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
        ByteBuffer checksum = ByteBuffer.wrap(digest.digest());
        long position = Integer.BYTES * 2L;
        int zeroWrites = 0;
        while (checksum.hasRemaining()) {
          int n = channel.write(checksum, position);
          if (n < 0) {
            throw new EOFException("channel closed while writing fragment checksum");
          }
          if (n == 0) {
            if (++zeroWrites > 1024) {
              throw new IOException("channel made no write progress at " + position);
            }
          } else {
            zeroWrites = 0;
          }
          position += n;
        }
        channel.force(true);
      }
      try {
        Files.move(
            tmp, absolute, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException atomicUnsupported) {
        Files.move(tmp, absolute, StandardCopyOption.REPLACE_EXISTING);
      }
      forceDirectory(parent);
    } finally {
      Files.deleteIfExists(tmp);
    }
  }

  /**
   * Decode the sidecar at {@code file}. Returns {@link Optional#empty()} when the file is absent,
   * has the wrong magic/version, or is truncated/corrupt — the reader never throws on a bad file,
   * so a damaged sidecar is simply ignored (the node degrades to the network re-follow, no
   * correctness risk). {@code count} is validated against the remaining bytes before any per-block
   * allocation.
   */
  static Optional<Loaded> read(Path file) {
    return read(file, Integer.MAX_VALUE);
  }

  static Optional<Loaded> read(Path file, int maximumBlocks) {
    if (maximumBlocks < 0) {
      throw new IllegalArgumentException("maximumBlocks must be non-negative");
    }
    try {
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      BasicFileAttributes attributes =
          Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attributes.isRegularFile()
          || attributes.isSymbolicLink()
          || attributes.size() < Integer.BYTES * 2L
          || attributes.size() > MAX_FILE_BYTES) {
        return Optional.empty();
      }
    } catch (IOException unreadable) {
      return Optional.empty();
    }
    try (InputStream raw =
        Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      DataInputStream header = new DataInputStream(raw);
      int magic = header.readInt();
      int version = header.readInt();
      if (magic == MAGIC_V1 && version == VERSION_V1) {
        try (DataInputStream in = new DataInputStream(new BufferedInputStream(raw))) {
          return readPayload(in, maximumBlocks);
        }
      }
      if (magic != MAGIC_V2 || version != VERSION_V2) {
        return Optional.empty(); // a foreign / future format — ignore it
      }
      byte[] expectedDigest = header.readNBytes(DIGEST_LEN);
      if (expectedDigest.length != DIGEST_LEN) {
        return Optional.empty();
      }
      MessageDigest digest = sha256();
      try (DataInputStream in =
          new DataInputStream(new BufferedInputStream(new DigestInputStream(raw, digest)))) {
        Optional<Loaded> loaded = readPayload(in, maximumBlocks);
        if (loaded.isEmpty() || !MessageDigest.isEqual(expectedDigest, digest.digest())) {
          return Optional.empty();
        }
        return loaded;
      }
    } catch (EOFException truncated) {
      return Optional.empty(); // a crash-truncated tail — ignore the whole sidecar
    } catch (IOException | RuntimeException corrupt) {
      return Optional.empty();
    }
  }

  /**
   * CN70: like {@link #read(Path, int)}, but a sidecar that fails whole-file verification (a
   * digest mismatch, a corrupt or truncated record, trailing bytes) still yields the structurally
   * decodable, contiguous blocks that precede the first bad byte — the upstream VolatileDB parser
   * keeps every valid block before the first bad one and truncates there. The whole-file digest is
   * only a fast path: the caller ({@link ChainDb#reloadVolatileFragment}) re-validates every
   * returned block with the era-aware validator against its parent and the settled anchor, exactly
   * as it does for the digest-less BVF1 format, so no unverified block is ever published.
   * Returns empty for an absent file, a foreign magic or version, or when no block decodes.
   */
  static Optional<Loaded> readSalvaging(Path file, int maximumBlocks) {
    Optional<Loaded> verified = read(file, maximumBlocks);
    if (verified.isPresent()) {
      return verified;
    }
    try {
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      BasicFileAttributes attributes =
          Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
      if (!attributes.isRegularFile()
          || attributes.isSymbolicLink()
          || attributes.size() < Integer.BYTES * 2L
          || attributes.size() > MAX_FILE_BYTES) {
        return Optional.empty();
      }
    } catch (IOException unreadable) {
      return Optional.empty();
    }
    try (DataInputStream in =
        new DataInputStream(
            new BufferedInputStream(
                Files.newInputStream(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)))) {
      int magic = in.readInt();
      int version = in.readInt();
      if (magic == MAGIC_V2 && version == VERSION_V2) {
        in.readNBytes(DIGEST_LEN); // not trusted here: every block is validated by the caller
      } else if (magic != MAGIC_V1 || version != VERSION_V1) {
        return Optional.empty();
      }
      byte[] anchorHash = readBytes(in);
      int count = in.readInt();
      if (count < 0) {
        return Optional.empty();
      }
      List<StoredBlock> blocks = new ArrayList<>();
      long previousBlock = -1;
      long previousSlot = -1;
      try {
        for (int i = 0; i < Math.min(count, maximumBlocks); i++) {
          long blockNo = in.readLong();
          long slotNo = in.readLong();
          byte[] hash = readBytes(in);
          byte[] blockHeader = readBytes(in);
          byte[] body = readBytes(in);
          if (blockNo < 0
              || slotNo < 0
              || hash.length != HASH_LEN
              || (i > 0 && (blockNo != previousBlock + 1 || slotNo < previousSlot))) {
            break;
          }
          blocks.add(new StoredBlock(blockNo, slotNo, hash, blockHeader, body));
          previousBlock = blockNo;
          previousSlot = slotNo;
        }
      } catch (IOException | RuntimeException badRecord) {
        // the prefix decoded so far is what survives
      }
      return blocks.isEmpty() ? Optional.empty() : Optional.of(new Loaded(anchorHash, blocks));
    } catch (IOException | RuntimeException corrupt) {
      return Optional.empty();
    }
  }

  private static Optional<Loaded> readPayload(DataInputStream in, int maximumBlocks)
      throws IOException {
    byte[] anchorHash = readBytes(in);
    int count = in.readInt();
    if (count < 0 || count > maximumBlocks) {
      return Optional.empty();
    }
    List<StoredBlock> blocks = new ArrayList<>(Math.min(count, 4096));
    long previousBlock = -1;
    long previousSlot = -1;
    for (int i = 0; i < count; i++) {
      long blockNo = in.readLong();
      long slotNo = in.readLong();
      byte[] hash = readBytes(in);
      byte[] blockHeader = readBytes(in);
      byte[] body = readBytes(in);
      if (blockNo < 0
          || slotNo < 0
          || hash.length != HASH_LEN
          || (i > 0 && (blockNo != previousBlock + 1 || slotNo < previousSlot))) {
        return Optional.empty();
      }
      blocks.add(new StoredBlock(blockNo, slotNo, hash, blockHeader, body));
      previousBlock = blockNo;
      previousSlot = slotNo;
    }
    if (in.read() != -1) {
      return Optional.empty();
    }
    return Optional.of(new Loaded(anchorHash, blocks));
  }

  private static void writeBytes(DataOutputStream out, byte[] bytes) throws IOException {
    if (bytes.length > MAX_LEN) {
      throw new IOException("length " + bytes.length + " out of range");
    }
    out.writeInt(bytes.length);
    out.write(bytes);
  }

  private static byte[] readBytes(DataInputStream in) throws IOException {
    int len = in.readInt();
    if (len < 0 || len > MAX_LEN) {
      throw new IOException("length " + len + " out of range");
    }
    byte[] bytes = new byte[len];
    in.readFully(bytes);
    return bytes;
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError("SHA-256 is required by the Java platform", impossible);
    }
  }

  private static void forceDirectory(Path directory) throws IOException {
    try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
      channel.force(true);
    }
  }
}
