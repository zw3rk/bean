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
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * The pulser-freeze sidecar next to {@link LedgerCheckpointStore}. It is not the gov checkpoint
 * codec. The header carries the checkpoint's point. A file whose point does not match is ignored,
 * and TRUST resume falls back to the fresh fold.
 *
 * <p>Load never throws. A missing, truncated, or hash-mismatched file is empty, and so is a file of
 * another format version.
 */
public final class PulserFreezeSidecarStore {

  public static final String FILE_NAME = "ledger-checkpoint.pulser";

  static final String MAGIC = "bean-pulser-freeze";

  /**
   * WS46 (c): 2 marks a sidecar written after WS39. Format 1 is refused, so TRUST does not resume
   * from it. Binaries before WS39 wrote format 1 with a freeze folded at major 9 and without the
   * enacted-deposit returns and prunes, and nothing else in the file tells those apart from a
   * correct one.
   */
  static final int FORMAT_VERSION = 2;

  private static final int ARITY = 5;
  private static final int SHA256_LEN = 32;

  private PulserFreezeSidecarStore() {}

  public static Path defaultPath(Path dbDir) {
    return dbDir.resolve(FILE_NAME);
  }

  /** Write {@code payload} for {@code point}, atomically. The payload is opaque to this store. */
  public static void write(Path dir, Point point, byte[] payload) throws IOException {
    Objects.requireNonNull(dir, "dir");
    Objects.requireNonNull(point, "point");
    Objects.requireNonNull(payload, "payload");
    Files.createDirectories(dir);
    Path file = defaultPath(dir);
    Path tmp = Files.createTempFile(dir, FILE_NAME + ".", ".tmp");
    byte[] body = encodeBody(point, payload);
    byte[] digest = sha256(body);
    byte[] out = new byte[body.length + digest.length];
    System.arraycopy(body, 0, out, 0, body.length);
    System.arraycopy(digest, 0, out, body.length, digest.length);
    try (java.nio.channels.FileChannel ch =
        java.nio.channels.FileChannel.open(tmp, java.nio.file.StandardOpenOption.WRITE)) {
      ch.write(java.nio.ByteBuffer.wrap(out));
      ch.force(true);
    }
    try {
      Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException atomicUnsupported) {
      Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
    }
    fsyncDirectory(dir);
  }

  /**
   * The payload iff the file's point equals {@code expected}. Any other point, or any damage, is
   * empty.
   */
  public static Optional<byte[]> load(Path dir, Point expected) {
    if (dir == null || expected == null) {
      return Optional.empty();
    }
    Path file = defaultPath(dir);
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try {
      byte[] bytes = Files.readAllBytes(file);
      if (bytes.length < SHA256_LEN) {
        return Optional.empty();
      }
      int bodyLen = bytes.length - SHA256_LEN;
      byte[] body = Arrays.copyOfRange(bytes, 0, bodyLen);
      byte[] trailer = Arrays.copyOfRange(bytes, bodyLen, bytes.length);
      if (!MessageDigest.isEqual(sha256(body), trailer)) {
        return Optional.empty();
      }
      Decoded decoded = decodeBody(body);
      if (decoded.slot() != expected.slotNo() || !Arrays.equals(decoded.hash(), expected.hash())) {
        return Optional.empty();
      }
      return Optional.of(decoded.payload());
    } catch (IOException | RuntimeException ignored) {
      return Optional.empty();
    }
  }

  private record Decoded(long slot, byte[] hash, byte[] payload) {}

  private static byte[] encodeBody(Point point, byte[] payload) {
    return new CborWriter()
        .writeArrayHeader(ARITY)
        .writeText(MAGIC)
        .writeUInt(FORMAT_VERSION)
        .writeInt(point.slotNo())
        .writeBytes(point.hash())
        .writeBytes(payload)
        .toByteArray();
  }

  private static Decoded decodeBody(byte[] body) {
    CborReader r = new CborReader(java.lang.foreign.MemorySegment.ofArray(body));
    long n = r.readArrayHeader();
    if (n != ARITY) {
      throw new IllegalStateException("pulser sidecar arity " + n);
    }
    if (!MAGIC.equals(r.readTextString())) {
      throw new IllegalStateException("pulser sidecar magic");
    }
    if (r.readUInt() != FORMAT_VERSION) {
      throw new IllegalStateException("pulser sidecar version");
    }
    long slot = r.readInt();
    byte[] hash = CborSegments.bytes(r.readByteString());
    byte[] payload = CborSegments.bytes(r.readByteString());
    return new Decoded(slot, hash, payload);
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
