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
package com.zw3rk.bean.commons.io;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Objects;
import java.util.zip.CRC32;

/**
 * A defensive reader for small, versioned, on-disk binary artifacts (the LSM {@code Manifest}, run
 * index sidecars, snapshot headers). It generalises the {@code Manifest.read} header/field decoding
 * (finding E1 / STORE-01) so no format decoder trusts disk-derived numbers too far:
 *
 * <ul>
 *   <li><b>Header check</b> — a 4-byte magic and a 4-byte version validated against an accepted
 *       range before any field is read.
 *   <li><b>Bounded reads</b> — every read is checked against the bytes actually remaining, so a
 *       hostile length/offset can never index out of range or drive a huge {@code new byte[len]}
 *       allocation (the length is validated <em>before</em> allocation).
 *   <li><b>Checked arithmetic</b> — {@link #checkedRegion} composes a header + {@code count *
 *       recordBytes} region size with {@link Math#addExact}/{@link Math#multiplyExact}, turning a
 *       silent overflow into a clean failure.
 *   <li><b>Exact EOF</b> — {@link Reader#requireEnd} rejects trailing bytes.
 *   <li><b>Optional checksum</b> — a trailing CRC32 over the body, verified on open.
 *   <li><b>Path guard</b> — {@link #requireBasename} rejects any name that is absolute, contains a
 *       separator, is {@code .}/{@code ..}, or normalises to escape a root directory (a {@code ../}
 *       run-file name must never open a file outside the store).
 * </ul>
 *
 * <p>The reader operates over an in-memory {@code byte[]} (these artifacts are small; large stores
 * mmap their data but still validate a fixed header up front). Reads are big-endian, matching {@code
 * DataOutputStream} (what {@code Manifest} writes).
 */
public final class VerifiedArtifact {

  private VerifiedArtifact() {}

  /** A corrupt/hostile/incompatible artifact: bad magic/version, short read, overflow, bad name. */
  public static final class FormatException extends IOException {
    public FormatException(String message) {
      super(message);
    }
  }

  private static final int HEADER_BYTES = 8; // magic(4) + version(4)
  private static final int CRC_BYTES = 4;

  /**
   * Open {@code data}, validating the magic and that the version is in {@code [minVersion,
   * maxVersion]}. The returned {@link Reader} is positioned just after the 8-byte header.
   */
  public static Reader open(byte[] data, int magic, int minVersion, int maxVersion)
      throws FormatException {
    return open(data, magic, minVersion, maxVersion, data == null ? 0 : data.length);
  }

  /**
   * Open {@code data} and additionally verify a trailing 4-byte big-endian CRC32 over everything
   * before it (as written by {@link #appendCrc32}). The reader's usable region excludes the
   * checksum.
   */
  public static Reader openWithCrc32(byte[] data, int magic, int minVersion, int maxVersion)
      throws FormatException {
    Objects.requireNonNull(data, "data");
    if (data.length < HEADER_BYTES + CRC_BYTES) {
      throw new FormatException("artifact too short for header + checksum: " + data.length);
    }
    int bodyLen = data.length - CRC_BYTES;
    long want = crc32(data, 0, bodyLen);
    long got = readU32(data, bodyLen);
    if (want != got) {
      throw new FormatException(
          "checksum mismatch: computed " + Long.toHexString(want) + " != stored "
              + Long.toHexString(got));
    }
    return open(data, magic, minVersion, maxVersion, bodyLen);
  }

  private static Reader open(byte[] data, int magic, int minVersion, int maxVersion, int limit)
      throws FormatException {
    Objects.requireNonNull(data, "data");
    if (minVersion > maxVersion) {
      throw new IllegalArgumentException("minVersion > maxVersion");
    }
    if (limit < HEADER_BYTES) {
      throw new FormatException("artifact too short for header: " + limit);
    }
    int gotMagic = readS32(data, 0);
    if (gotMagic != magic) {
      throw new FormatException(
          "bad magic: 0x" + Integer.toHexString(gotMagic) + " != 0x" + Integer.toHexString(magic));
    }
    int version = readS32(data, 4);
    if (version < minVersion || version > maxVersion) {
      throw new FormatException(
          "unsupported version " + version + " (accept [" + minVersion + "," + maxVersion + "])");
    }
    return new Reader(data, limit, version);
  }

  /**
   * Compose {@code headerBytes + count * recordBytes} with checked arithmetic, so a huge/negative
   * {@code count} cannot overflow into a small (or negative) "expected size". All inputs must be
   * non-negative. Throws {@link FormatException} on overflow or a negative input.
   */
  public static long checkedRegion(long headerBytes, long count, long recordBytes)
      throws FormatException {
    if (headerBytes < 0 || count < 0 || recordBytes < 0) {
      throw new FormatException(
          "negative region input: header=" + headerBytes + " count=" + count + " rec=" + recordBytes);
    }
    try {
      return Math.addExact(headerBytes, Math.multiplyExact(count, recordBytes));
    } catch (ArithmeticException overflow) {
      throw new FormatException(
          "region size overflow: " + headerBytes + " + " + count + " * " + recordBytes);
    }
  }

  /** Require {@code 0 <= count <= max}, returning it; else {@link FormatException}. */
  public static int requireCount(int count, int max) throws FormatException {
    if (count < 0 || count > max) {
      throw new FormatException("count " + count + " out of range [0," + max + "]");
    }
    return count;
  }

  /**
   * Validate {@code name} as a bare filename under {@code root}, returning the resolved path.
   * Rejects an absolute path, any path separator, {@code .}/{@code ..}, and anything that normalises
   * outside {@code root}. This is the guard a manifest-driven {@code open(name)} needs so a hostile
   * manifest cannot name {@code ../../etc/passwd}.
   */
  public static Path requireBasename(String name, Path root) throws FormatException {
    Objects.requireNonNull(root, "root");
    if (name == null || name.isBlank()) {
      throw new FormatException("empty artifact name");
    }
    if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0) {
      throw new FormatException("artifact name must not contain a separator: " + name);
    }
    Path candidate;
    try {
      candidate = Path.of(name);
    } catch (InvalidPathException e) {
      throw new FormatException("invalid artifact name: " + name);
    }
    if (candidate.isAbsolute() || candidate.getNameCount() != 1) {
      throw new FormatException("artifact name must be a bare filename: " + name);
    }
    String only = candidate.getName(0).toString();
    if (only.equals(".") || only.equals("..")) {
      throw new FormatException("artifact name must not be '.' or '..': " + name);
    }
    Path base = root.toAbsolutePath().normalize();
    Path resolved = base.resolve(only).normalize();
    if (!resolved.startsWith(base)) {
      throw new FormatException("artifact name escapes the root: " + name);
    }
    return resolved;
  }

  /** Return {@code body} with a 4-byte big-endian CRC32 (over {@code body}) appended. */
  public static byte[] appendCrc32(byte[] body) {
    Objects.requireNonNull(body, "body");
    byte[] out = Arrays.copyOf(body, body.length + CRC_BYTES);
    long crc = crc32(body, 0, body.length);
    out[body.length] = (byte) (crc >>> 24);
    out[body.length + 1] = (byte) (crc >>> 16);
    out[body.length + 2] = (byte) (crc >>> 8);
    out[body.length + 3] = (byte) crc;
    return out;
  }

  private static long crc32(byte[] data, int off, int len) {
    CRC32 crc = new CRC32();
    crc.update(data, off, len);
    return crc.getValue();
  }

  private static int readS32(byte[] d, int off) {
    return ((d[off] & 0xFF) << 24)
        | ((d[off + 1] & 0xFF) << 16)
        | ((d[off + 2] & 0xFF) << 8)
        | (d[off + 3] & 0xFF);
  }

  private static long readU32(byte[] d, int off) {
    return readS32(d, off) & 0xFFFF_FFFFL;
  }

  /** A bounded, big-endian cursor over an artifact body (positioned after the 8-byte header). */
  public static final class Reader {
    private final byte[] data;
    private final int limit;
    private final int version;
    private int pos;

    private Reader(byte[] data, int limit, int version) {
      this.data = data;
      this.limit = limit;
      this.version = version;
      this.pos = HEADER_BYTES;
    }

    /** The validated version from the header. */
    public int version() {
      return version;
    }

    /** Bytes not yet consumed within the usable region. */
    public int remaining() {
      return limit - pos;
    }

    /** Require at least {@code n} bytes remaining; else {@link FormatException}. */
    public void requireRemaining(int n) throws FormatException {
      if (n < 0) {
        throw new FormatException("negative length: " + n);
      }
      if (remaining() < n) {
        throw new FormatException("short read: need " + n + ", have " + remaining());
      }
    }

    public int readInt() throws FormatException {
      requireRemaining(4);
      int v = readS32(data, pos);
      pos += 4;
      return v;
    }

    public long readLong() throws FormatException {
      requireRemaining(8);
      long v = 0;
      for (int i = 0; i < 8; i++) {
        v = (v << 8) | (data[pos + i] & 0xFF);
      }
      pos += 8;
      return v;
    }

    public int readUnsignedShort() throws FormatException {
      requireRemaining(2);
      int v = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
      pos += 2;
      return v;
    }

    public int readUnsignedByte() throws FormatException {
      requireRemaining(1);
      return data[pos++] & 0xFF;
    }

    /**
     * Read exactly {@code n} bytes. {@code n} is validated against the remaining bytes <em>before</em>
     * the {@code new byte[n]} allocation, so a hostile length cannot force an over-allocation.
     */
    public byte[] readBytes(int n) throws FormatException {
      requireRemaining(n);
      byte[] out = Arrays.copyOfRange(data, pos, pos + n);
      pos += n;
      return out;
    }

    /** Read a {@code u16}-length-prefixed UTF-8 string, rejecting a declared length &gt; {@code maxLen}. */
    public String readShortString(int maxLen) throws FormatException {
      int len = readUnsignedShort();
      if (len > maxLen) {
        throw new FormatException("string length " + len + " exceeds max " + maxLen);
      }
      return new String(readBytes(len), StandardCharsets.UTF_8);
    }

    /** Assert the body is fully consumed — no trailing bytes. */
    public void requireEnd() throws FormatException {
      if (pos != limit) {
        throw new FormatException("unexpected trailing bytes: " + remaining() + " left");
      }
    }
  }
}
