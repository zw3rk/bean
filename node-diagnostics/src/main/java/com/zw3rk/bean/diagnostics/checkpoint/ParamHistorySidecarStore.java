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
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * PARAM-RESTORE (phase 2): the governed-parameter history next to {@link LedgerCheckpointStore}.
 * The payload is the enacted {@code protocol_param_update} maps by entering epoch, opaque to this
 * store (the node encodes and decodes it); the file binds it to the checkpoint's settled point so
 * a TRUST resume can tell that the history is the one that checkpoint was written with.
 *
 * <p>File {@value #FILE_NAME}, directly under the db directory, written atomically like the pulser
 * sidecar ({@link PulserFreezeSidecarStore}). Body {@code [MAGIC, FORMAT_VERSION, slot, hash,
 * payload]}, then the SHA-256 of the body.
 *
 * <p>Load never throws. A missing, truncated, hash-mismatched or symlinked file, a file of another
 * format version or magic, and a file for another point are all empty, and {@link #probe} says
 * which. A checkpoint whose history is empty here is not resumed (the node folds afresh).
 */
public final class ParamHistorySidecarStore {

  public static final String FILE_NAME = "ledger-checkpoint.params";

  static final String MAGIC = "bean-param-history";

  /** Version 1: the layout above. Any other version is refused, not guessed at. */
  static final int FORMAT_VERSION = 1;

  private static final int ARITY = 5;
  private static final int SHA256_LEN = 32;

  /** Largest file load will read; a bigger one is empty (fresh fold), never read whole. */
  static final long MAX_FILE_BYTES = 64L << 20;

  private ParamHistorySidecarStore() {}

  public static Path defaultPath(Path dbDir) {
    return dbDir.resolve(FILE_NAME);
  }

  /**
   * What the node says about a payload this store cannot read: {@code null} when it can use it,
   * else the reason it cannot. Run by {@link LedgerCheckpointResume#validate} on a sha-valid
   * payload so an unusable one is refused before the overlay is kept.
   */
  @FunctionalInterface
  public interface PayloadCheck {
    String problem(byte[] payload);
  }

  /** The result of reading the sidecar for a point: the payload, or why there is none. */
  public record Probe(Optional<byte[]> payload, String reason) {
    public boolean present() {
      return payload.isPresent();
    }
  }

  /** Write {@code payload} for {@code point}, atomically (temp file, fsync, move, fsync dir). */
  public static void write(Path dir, Point point, byte[] payload) throws IOException {
    writeBody(dir, encodeBody(FORMAT_VERSION, point, payload));
  }

  /** Test seam: write a file of any {@code version} with a valid hash, to read it back refused. */
  static void writeWithVersion(Path dir, int version, Point point, byte[] payload)
      throws IOException {
    writeBody(dir, encodeBody(version, point, payload));
  }

  private static void writeBody(Path dir, byte[] body) throws IOException {
    Objects.requireNonNull(dir, "dir");
    Files.createDirectories(dir);
    Path file = defaultPath(dir);
    Path tmp = Files.createTempFile(dir, FILE_NAME + ".", ".tmp");
    byte[] digest = sha256(body);
    byte[] out = new byte[body.length + digest.length];
    System.arraycopy(body, 0, out, 0, body.length);
    System.arraycopy(digest, 0, out, body.length, digest.length);
    try {
      try (java.nio.channels.FileChannel ch =
          java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
        // A single write may transfer only part of the buffer: drain it before forcing, or a short
        // write would publish a truncated sidecar (STO38-1, as the pulser sidecar).
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(out);
        while (buf.hasRemaining()) {
          if (ch.write(buf) <= 0) {
            throw new IOException("short write to ParamHistorySidecarStore");
          }
        }
        ch.force(true);
      }
      try {
        Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      } catch (IOException atomicUnsupported) {
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException | RuntimeException writeFails) {
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException cleanupFails) {
        writeFails.addSuppressed(cleanupFails);
      }
      throw writeFails;
    }
    fsyncDirectory(dir);
  }

  /** The payload iff the file's point equals {@code expected}. Anything else is empty. */
  public static Optional<byte[]> load(Path dir, Point expected) {
    return probe(dir, expected).payload();
  }

  /**
   * AD154: size and read through ONE NOFOLLOW handle, so a symlink swapped in after the caller's
   * regular-file check is refused (the open fails with an IOException) rather than followed.
   * Returns {@code null} when the file exceeds {@link #MAX_FILE_BYTES}.
   */
  static byte[] readBoundedNoFollow(Path file) throws IOException {
    try (java.nio.channels.SeekableByteChannel ch =
        Files.newByteChannel(
            file, java.nio.file.StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)) {
      if (ch.size() > MAX_FILE_BYTES) {
        return null;
      }
      java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate((int) ch.size());
      while (buf.hasRemaining() && ch.read(buf) >= 0) {
        // keep reading until full or EOF
      }
      return Arrays.copyOf(buf.array(), buf.position());
    }
  }

  /** As {@link #load}, with the reason a payload is absent (for the boot log). Never throws. */
  public static Probe probe(Path dir, Point expected) {
    if (dir == null || expected == null) {
      return none("no directory or no point to look for");
    }
    Path file = defaultPath(dir);
    try {
      // A symlink is refused, not followed: the sidecar must be the file this node wrote.
      if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
        return none("no " + FILE_NAME + " beside the checkpoint");
      }
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
        return none(FILE_NAME + " is not a regular file");
      }
      byte[] bytes = readBoundedNoFollow(file);
      if (bytes == null) {
        return none(FILE_NAME + " is larger than " + MAX_FILE_BYTES + " bytes");
      }
      if (bytes.length < SHA256_LEN) {
        return none(FILE_NAME + " is truncated");
      }
      int bodyLen = bytes.length - SHA256_LEN;
      byte[] body = Arrays.copyOfRange(bytes, 0, bodyLen);
      byte[] trailer = Arrays.copyOfRange(bytes, bodyLen, bytes.length);
      if (!MessageDigest.isEqual(sha256(body), trailer)) {
        return none(FILE_NAME + " fails its sha256 (damaged or truncated)");
      }
      CborReader r = new CborReader(java.lang.foreign.MemorySegment.ofArray(body));
      if (r.readArrayHeader() != ARITY || !MAGIC.equals(r.readTextString())) {
        return none(FILE_NAME + " is not a parameter-history sidecar");
      }
      long version = r.readUInt();
      if (version != FORMAT_VERSION) {
        return none(FILE_NAME + " is format version " + version + ", this build reads 1");
      }
      long slot = r.readInt();
      byte[] hash = CborSegments.bytes(r.readByteString());
      byte[] payload = CborSegments.bytes(r.readByteString());
      if (r.hasRemaining()) {
        return none(FILE_NAME + " has trailing bytes");
      }
      if (slot != expected.slotNo() || !Arrays.equals(hash, expected.hash())) {
        return none(
            FILE_NAME + " is for slot " + slot + ", the checkpoint is at slot "
                + expected.slotNo());
      }
      return new Probe(Optional.of(payload), "");
    } catch (IOException | RuntimeException | OutOfMemoryError unreadable) {
      // Load never throws: an allocation failure on a huge file is a fresh fold, not a boot abort.
      return none(FILE_NAME + " is unreadable: " + unreadable);
    }
  }

  private static Probe none(String reason) {
    return new Probe(Optional.empty(), reason);
  }

  private static byte[] encodeBody(int version, Point point, byte[] payload) {
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(payload, "payload");
    return new CborWriter()
        .writeArrayHeader(ARITY)
        .writeText(MAGIC)
        .writeUInt(version)
        .writeInt(point.slotNo())
        .writeBytes(point.hash())
        .writeBytes(payload)
        .toByteArray();
  }

  private static byte[] sha256(byte[] data) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(data);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static void fsyncDirectory(Path dir) {
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(dir, java.nio.file.StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException ignored) {
      // Some filesystems refuse to open a directory for fsync.
    }
  }
}
