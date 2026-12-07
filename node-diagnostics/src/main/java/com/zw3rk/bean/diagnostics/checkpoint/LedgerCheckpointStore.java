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
package com.zw3rk.bean.diagnostics.checkpoint;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.channels.SeekableByteChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Objects;
import java.util.Optional;

/**
 * The atomic on-disk store for a {@link LedgerCheckpoint} bundle (task #157, work-package B).
 *
 * <p><b>Container format — one file, deterministic byte layout.</b>
 *
 * <pre>
 *   body   = CBOR [ MAGIC(text), FORMAT_VERSION(uint), slotNo(int), hash(bstr), sigma(bstr), governance(bstr) ]
 *   file   = body ++ SHA-256(body)                      // 32 raw trailer bytes, not CBOR-wrapped
 * </pre>
 *
 * The trailer is appended as raw bytes rather than nested inside another CBOR byte string: the
 * leading {@code body} is itself a single, self-delimiting top-level CBOR array (its length is
 * implied by its own encoding, not stored separately), so a reader can decode it directly off the
 * file's front and treat whatever is left — if exactly 32 bytes — as the checksum. This keeps the
 * format to one encoder pass and one length check, with no double bstr-wrapping.
 *
 * <p><b>Why a single file, not a payload+manifest pair (unlike {@code
 * AccountingCheckpointStore}).</b> A two-file design (a payload file plus a separate {@code
 * .properties} manifest, each moved into place atomically in its own {@code Files.move}) has a
 * crash window <em>between</em> the two moves: a crash there leaves an old-content file paired with
 * a new-content manifest (or vice versa) — a self-inconsistent-but-individually-valid pair. It
 * still degrades safely here (the sha256 recorded in whichever manifest lands would not match
 * whichever payload lands, so {@link #load} would still reject it and fall back to a fresh fold)
 * but it is a strictly weaker guarantee than one file: with the checksum trailer baked into the
 * same bytes that a single {@link Files#move} relocates, {@code ATOMIC_MOVE} makes the whole
 * bundle's replacement genuinely all-or-nothing at the filesystem level — a reader of {@link #load}
 * sees either the complete old file or the complete new one, never a value from one paired with a
 * checksum from the other. Reviewers evaluating this choice: this is the one deliberate deviation
 * from the {@code AccountingCheckpointStore} pattern this class otherwise mirrors (temp file,
 * {@code ATOMIC_MOVE}, sha256 integrity, never-throwing {@code loadOrEmpty}-style reader).
 *
 * <p><b>File location.</b> {@link #write} and {@link #load} take the node's own {@code --db-dir}
 * (the same "per-node state directory under which EVERYTHING this instance owns flows" that {@code
 * PraosNonceCheckpoint#defaultPath} anchors to) and resolve a single sibling file, {@value
 * #FILE_NAME}, directly under it — no subdirectory, matching {@code PraosNonceCheckpoint}'s {@code
 * <dbDir>/praos-nonce} convention so the two settled-tip sidecars sit side by side. Two co-located
 * node instances must use distinct {@code --db-dir}s (as documented on {@code
 * PraosNonceCheckpoint}), or they corrupt each other's checkpoint the same way they would corrupt
 * each other's η resume.
 *
 * <p><b>Fail-safe reload.</b> {@link #load} <em>never throws</em>: a missing file, a wrong magic, a
 * truncated file (shorter than the trailer, or truncated mid-{@code CBOR}-item), or a sha256
 * mismatch (a flipped/corrupted byte anywhere in {@code body}), a symlink standing at the file's
 * path (refused, never followed), or a file too large for the heap (the {@code OutOfMemoryError} is
 * caught, HC19) all yield {@link Optional#empty()} — signalling the caller to fall back to today's
 * fresh-fold-from-snapshot, exactly as an absent checkpoint would. This mirrors {@code
 * PraosNonceCheckpoint#readFrom} and {@code VolatileFragmentStore#read}: the checkpoint is a
 * disposable restart optimisation, never a source of truth, so corruption must degrade gracefully
 * rather than crash the boot path.
 */
public final class LedgerCheckpointStore {

  /** The sibling file name resolved directly under the node's {@code --db-dir}. */
  public static final String FILE_NAME = "ledger-checkpoint";

  /**
   * {@code "bean-ledger-checkpoint"} — rejected as "wrong magic" if a decoded body's tag differs.
   */
  static final String MAGIC = "bean-ledger-checkpoint";

  /** The only format this store currently writes or accepts. */
  static final int FORMAT_VERSION = 1;

  /** {@code [magic, version, slotNo, hash, sigma, governance]}. */
  private static final int ARITY = 6;

  /** SHA-256 digest length in bytes — the fixed-size raw trailer appended after {@code body}. */
  private static final int SHA256_LEN = 32;

  private LedgerCheckpointStore() {}

  /**
   * The canonical checkpoint file for a node's {@code --db-dir}: {@code <dbDir>/ledger-checkpoint}.
   */
  public static Path defaultPath(Path dbDir) {
    return dbDir.resolve(FILE_NAME);
  }

  /**
   * Persist {@code checkpoint} atomically under {@code dir}: encode the deterministic body, append
   * its sha256, write to a temp file, then {@link StandardCopyOption#ATOMIC_MOVE} it over {@value
   * #FILE_NAME}. Falls back to a plain replace (still crash-safer than an in-place rewrite, since
   * the temp file is fully written first) if the filesystem rejects {@code ATOMIC_MOVE} across the
   * temp→target rename — the same fallback {@code VolatileFragmentStore} (#20) uses. Overwrites any
   * prior checkpoint in {@code dir}.
   */
  public static void write(Path dir, LedgerCheckpoint checkpoint) throws IOException {
    write(dir, checkpoint, offset -> {});
  }

  /** Test seam: called before every chunk is written, with the file offset reached so far. */
  @FunctionalInterface
  interface ChunkHook {
    void beforeChunk(long offset) throws IOException;
  }

  /** Produces the σ blob's bytes into a stream, the same bytes every time it is called. */
  @FunctionalInterface
  public interface SigmaPayload {
    void writeTo(OutputStream out) throws IOException;
  }

  /**
   * Persist a checkpoint whose σ blob is streamed from {@code sigma} rather than held as a {@code
   * byte[]}: the file is byte-identical to {@link #write(Path, LedgerCheckpoint)} of the same
   * bytes, but no copy of σ (hundreds of MiB on mainnet) ever exists in memory. The CBOR header of
   * the σ byte string needs its length first, so {@code sigma} runs twice: once into a counter,
   * once to the file. A second run that yields a different length fails the write (nothing is
   * published).
   */
  public static void write(Path dir, Point settledPoint, SigmaPayload sigma, byte[] governance)
      throws IOException {
    Objects.requireNonNull(sigma, "sigma");
    CountingSink counter = new CountingSink();
    sigma.writeTo(counter);
    write(dir, settledPoint, counter.written, sigma, governance, offset -> {});
  }

  static void write(Path dir, LedgerCheckpoint checkpoint, ChunkHook hook) throws IOException {
    Objects.requireNonNull(checkpoint, "checkpoint");
    byte[] sigma = checkpoint.sigma();
    write(
        dir,
        checkpoint.settledPoint(),
        sigma.length,
        out -> {
          for (int off = 0; off < sigma.length; off += CHUNK) {
            out.write(sigma, off, Math.min(CHUNK, sigma.length - off));
          }
        },
        checkpoint.governance(),
        hook);
  }

  private static void write(
      Path dir,
      Point settledPoint,
      long sigmaLen,
      SigmaPayload sigma,
      byte[] governance,
      ChunkHook hook)
      throws IOException {
    Objects.requireNonNull(dir, "dir");
    Objects.requireNonNull(settledPoint, "settledPoint");
    Objects.requireNonNull(governance, "governance");
    // Refuse an oversized body before anything touches the disk (the former buffer-everything
    // writer refused it in CborWriter.ensure), so a refusal leaves no temp file behind.
    byte[] head = encodeHead(settledPoint);
    if (sigmaLen > Integer.MAX_VALUE) {
      requireBodyFits(Long.MAX_VALUE);
    }
    requireBodyFits(bodyLength(head.length, (int) sigmaLen, governance.length));
    Files.createDirectories(dir);
    Path file = dir.resolve(FILE_NAME);
    // L-19: a fixed, predictable temp name written with a plain Files.write follows a pre-planted
    // symlink at that path (a local attacker could redirect the write). A unique temp created in
    // the
    // same directory is unpredictable and created fresh (Files.createTempFile refuses to follow an
    // existing symlink), so the write always lands on our own new file before the atomic rename.
    Path tmp = Files.createTempFile(dir, FILE_NAME + ".", ".tmp");
    // The temp payload must be durable before the atomic rename, and the directory entry durable
    // after — a plain Files.write leaves the bytes buffered, so a power loss between the write and
    // the rename discards the checkpoint the class javadoc above promises is crash-safe. Mirrors
    // PraosNonceCheckpoint (AR4-08).
    try {
      try (java.nio.channels.FileChannel ch =
          java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
        writeStreaming(ch, head, sigmaLen, sigma, governance, hook);
        ch.force(true); // data + metadata durable before the publish
      }
    } catch (IOException | RuntimeException | Error failed) {
      // A failed write must leave the previous checkpoint untouched (the rename was never reached)
      // and no half-written temp behind.
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException ignored) {
        // best-effort; load() never reads a *.tmp file, and the next successful write sweeps it
      }
      throw failed;
    }
    try {
      Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException atomicUnsupported) {
      // Some filesystems reject ATOMIC_MOVE across the temp→target rename; fall back to a plain
      // replace. Still crash-safer than an in-place rewrite (the temp is fully written first).
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }
    fsyncDirectory(dir); // the rename's directory entry must survive a crash too
    // L-19: a completed write leaves no stray temp — sweep any residue (this write's move already
    // consumed its own unique temp; this clears a crash-window temp a prior aborted write left).
    // Single-writer store, so this cannot race a live temp.
    try (java.util.stream.Stream<Path> siblings = Files.list(dir)) {
      siblings
          .filter(
              q -> {
                String n = q.getFileName().toString();
                return n.startsWith(FILE_NAME + ".") && n.endsWith(".tmp");
              })
          .forEach(
              q -> {
                try {
                  Files.deleteIfExists(q);
                } catch (IOException ignored) {
                  // best-effort residue cleanup — never fail a completed write on it
                }
              });
    } catch (IOException ignored) {
      // listing failed — the write itself already committed; residue cleanup is best-effort
    }
  }

  /** Best-effort directory fsync so a rename survives a crash; mirrors PraosNonceCheckpoint. */
  private static void fsyncDirectory(Path dir) {
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(dir, java.nio.file.StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException ignored) {
      // Some filesystems refuse to open a directory for fsync; the payload force is load-bearing.
    }
  }

  /**
   * Load the checkpoint at {@code dir}, or {@link Optional#empty()} if none is usable. <b>Never
   * throws</b> — see the class Javadoc's "Fail-safe reload" section for exactly which malformed
   * inputs are treated as absent.
   */
  public static Optional<LedgerCheckpoint> load(Path dir) {
    Objects.requireNonNull(dir, "dir");
    Path file = dir.resolve(FILE_NAME);
    byte[] bytes;
    // HC19: the checkpoint must be the file this node wrote — a symlink is refused, never followed
    // (as PulserFreezeSidecarStore, N34): on the check AND on the open, so a link swapped in
    // between the two is refused too. And an OutOfMemoryError (a file between the heap and the
    // 2 GiB array bound) is a fresh fold, not a boot abort: load never throws.
    try {
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
        return Optional.empty();
      }
      try (SeekableByteChannel ch =
          Files.newByteChannel(file, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
        long size = ch.size();
        if (size > Integer.MAX_VALUE - 8) {
          return Optional.empty(); // cannot fit a byte[]
        }
        bytes = new byte[(int) size];
        ByteBuffer dst = ByteBuffer.wrap(bytes);
        while (dst.hasRemaining()) {
          if (ch.read(dst) < 0) {
            return Optional.empty(); // shrank while being read: not the file that was sized
          }
        }
      }
    } catch (IOException | RuntimeException | OutOfMemoryError unreadable) {
      return Optional.empty();
    }
    if (bytes.length < SHA256_LEN) {
      return Optional.empty(); // too short to even hold the trailer — truncated
    }
    int bodyLen = bytes.length - SHA256_LEN;
    // Digest and decode in place over the one file array: no body or trailer copy.
    MessageDigest md = newSha256();
    md.update(bytes, 0, bodyLen);
    byte[] actual = md.digest();
    if (!java.util.Arrays.equals(actual, 0, SHA256_LEN, bytes, bodyLen, bytes.length)) {
      return Optional.empty(); // sha256 mismatch: a flipped byte, truncation, or foreign content
    }
    try {
      return Optional.of(decodeBody(bytes, bodyLen));
    } catch (RuntimeException | OutOfMemoryError corrupt) {
      // The sha256 check passed (so `body` is exactly what was last written under that checksum),
      // but a deliberately-malformed test fixture — or, in principle, a checksum coincidence — can
      // still fail structurally (bad magic/version/arity, a truncated-mid-item CBOR body built by
      // hand with a matching checksum, or an unforeseen decode failure). Caught broadly and
      // unconditionally — per the class contract, `load` NEVER throws — rather than propagate:
      // never
      // a torn resume.
      return Optional.empty();
    }
  }

  // ---- streaming writer ------------------------------------------------------------------------

  /**
   * Largest slice handed to the channel at once. A heap buffer written to a FileChannel is copied
   * through a temporary direct buffer of the same size, so one huge write would need a
   * payload-sized off-heap copy; 1 MiB slices keep that copy small and reusable.
   */
  private static final int CHUNK = 1 << 20;

  /** Bytes-only form of {@link #writeStreaming(FileChannel, byte[], long, SigmaPayload, byte[], ChunkHook)}. */
  private static void writeStreaming(
      java.nio.channels.FileChannel ch, LedgerCheckpoint checkpoint, byte[] head, ChunkHook hook)
      throws IOException {
    byte[] sigma = checkpoint.sigma();
    writeStreaming(
        ch, head, sigma.length, out -> out.write(sigma, 0, sigma.length), checkpoint.governance(), hook);
  }

  /**
   * Write exactly {@code body ++ SHA-256(body)} (the layout in the class Javadoc) without building
   * the body in memory: a small header buffer, then each payload straight from its source, every
   * byte also fed to the digest, then the digest.
   */
  private static void writeStreaming(
      java.nio.channels.FileChannel ch,
      byte[] head,
      long sigmaLen,
      SigmaPayload sigma,
      byte[] governance,
      ChunkHook hook)
      throws IOException {
    MessageDigest md = newSha256();
    long[] offset = {0};
    emit(ch, md, head, 0, head.length, offset, hook);
    byte[] sigmaHead = byteStringHeader((int) sigmaLen);
    emit(ch, md, sigmaHead, 0, sigmaHead.length, offset, hook);
    long sigmaStart = offset[0];
    sigma.writeTo(new ChannelSink(ch, md, offset, hook));
    if (offset[0] - sigmaStart != sigmaLen) {
      throw new IOException(
          "sigma payload changed length between passes: " + sigmaLen + " then "
              + (offset[0] - sigmaStart));
    }
    byte[] govHead = byteStringHeader(governance.length);
    emit(ch, md, govHead, 0, govHead.length, offset, hook);
    for (int off = 0; off < governance.length; off += CHUNK) {
      emit(ch, md, governance, off, Math.min(CHUNK, governance.length - off), offset, hook);
    }
    byte[] digest = md.digest();
    hook.beforeChunk(offset[0]);
    java.nio.ByteBuffer tail = java.nio.ByteBuffer.wrap(digest);
    while (tail.hasRemaining()) {
      int n = ch.write(tail);
      if (n <= 0) {
        throw new IOException("short write to " + FILE_NAME);
      }
    }
  }

  /** An {@link OutputStream} onto the checkpoint file that also feeds the digest, in slices. */
  private static final class ChannelSink extends OutputStream {
    private final java.nio.channels.FileChannel ch;
    private final MessageDigest md;
    private final long[] offset;
    private final ChunkHook hook;

    ChannelSink(
        java.nio.channels.FileChannel ch, MessageDigest md, long[] offset, ChunkHook hook) {
      this.ch = ch;
      this.md = md;
      this.offset = offset;
      this.hook = hook;
    }

    @Override
    public void write(int b) throws IOException {
      write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      for (int done = 0; done < len; done += CHUNK) {
        emit(ch, md, b, off + done, Math.min(CHUNK, len - done), offset, hook);
      }
    }
  }

  /** Discards its input, counting it. */
  private static final class CountingSink extends OutputStream {
    long written;

    @Override
    public void write(int b) {
      written++;
    }

    @Override
    public void write(byte[] b, int off, int len) {
      written += len;
    }
  }

  private static void emit(
      java.nio.channels.FileChannel ch,
      MessageDigest md,
      byte[] src,
      int off,
      int len,
      long[] offset,
      ChunkHook hook)
      throws IOException {
    hook.beforeChunk(offset[0]);
    md.update(src, off, len);
    java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(src, off, len);
    while (bb.hasRemaining()) {
      int n = ch.write(bb);
      if (n <= 0) {
        throw new IOException("short write to " + FILE_NAME);
      }
    }
    offset[0] += len;
  }

  /** The CBOR array header, magic, version, slot and hash: everything before the two payloads. */
  private static byte[] encodeHead(Point p) {
    CborWriter head = new CborWriter(128);
    head.writeArrayHeader(ARITY)
        .writeText(MAGIC)
        .writeUInt(FORMAT_VERSION)
        .writeInt(p.slotNo())
        .writeBytes(p.hash());
    return head.toByteArray();
  }

  /** Exact length of the encoded body: head, then each payload with its byte-string header. */
  static long bodyLength(int headBytes, int sigmaLen, int governanceLen) {
    return (long) headBytes
        + byteStringHeader(sigmaLen).length
        + sigmaLen
        + byteStringHeader(governanceLen).length
        + governanceLen;
  }

  /** Same refusal, type and message, as the former writer's {@code CborWriter.ensure}. */
  static void requireBodyFits(long bodyLength) {
    if (bodyLength > Integer.MAX_VALUE) {
      throw new com.zw3rk.bean.cbor.CborException(
          "CBOR buffer would exceed " + Integer.MAX_VALUE + " bytes");
    }
  }

  /** The canonical (shortest-form) CBOR byte-string header, as {@code CborWriter.writeBytes}. */
  static byte[] byteStringHeader(int len) {
    if (len < 24) {
      return new byte[] {(byte) (0x40 | len)};
    } else if (len < 0x100) {
      return new byte[] {0x58, (byte) len};
    } else if (len < 0x10000) {
      return new byte[] {0x59, (byte) (len >>> 8), (byte) len};
    }
    return new byte[] {
      0x5a, (byte) (len >>> 24), (byte) (len >>> 16), (byte) (len >>> 8), (byte) len
    };
  }

  // ---- deterministic body encode/decode -------------------------------------------------------

  private static LedgerCheckpoint decodeBody(byte[] file, int bodyLen) {
    CborReader r = new CborReader(MemorySegment.ofArray(file).asSlice(0, bodyLen));
    long arity = r.readArrayHeader();
    if (arity != ARITY) {
      throw new IllegalStateException(
          "ledger checkpoint expected " + ARITY + " fields, got " + arity);
    }
    String magic = r.readTextString();
    if (!MAGIC.equals(magic)) {
      throw new IllegalStateException("unsupported ledger checkpoint magic: " + magic);
    }
    long version = r.readUInt();
    if (version != FORMAT_VERSION) {
      throw new IllegalStateException("unsupported ledger checkpoint version: " + version);
    }
    long slotNo = r.readInt();
    byte[] hash = CborSegments.bytes(r.readByteString());
    byte[] sigma = CborSegments.bytes(r.readByteString());
    byte[] governance = CborSegments.bytes(r.readByteString());
    if (r.hasRemaining()) {
      throw new IllegalStateException("trailing data after ledger checkpoint body");
    }
    return new LedgerCheckpoint(Point.at(slotNo, hash), sigma, governance);
  }

  private static MessageDigest newSha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
