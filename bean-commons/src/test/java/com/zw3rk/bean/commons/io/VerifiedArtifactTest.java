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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.commons.io.VerifiedArtifact.FormatException;
import com.zw3rk.bean.commons.io.VerifiedArtifact.Reader;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Positive and negative tests for {@link VerifiedArtifact}. */
final class VerifiedArtifactTest {

  private static final int MAGIC = 0x424D414E; // "BMAN"

  /** Build a big-endian artifact body (magic + version + a caller-supplied payload). */
  private static byte[] artifact(int magic, int version, byte[] payload) {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bos)) {
      out.writeInt(magic);
      out.writeInt(version);
      out.write(payload);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bos.toByteArray();
  }

  private static byte[] payload(int intVal, long longVal, String name) {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bos)) {
      out.writeInt(intVal);
      out.writeLong(longVal);
      byte[] n = name.getBytes(java.nio.charset.StandardCharsets.UTF_8);
      out.writeShort(n.length);
      out.write(n);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    return bos.toByteArray();
  }

  // --- header + field reads: positive ----------------------------------------------------------

  @Test
  void readsValidArtifactAndReachesEofExactly() throws FormatException {
    byte[] data = artifact(MAGIC, 1, payload(42, 9_000_000_000L, "run-000001"));
    Reader r = VerifiedArtifact.open(data, MAGIC, 1, 1);
    assertEquals(1, r.version());
    assertEquals(42, r.readInt());
    assertEquals(9_000_000_000L, r.readLong());
    assertEquals("run-000001", r.readShortString(64));
    r.requireEnd();
  }

  @Test
  void acceptsVersionWithinRange() throws FormatException {
    byte[] data = artifact(MAGIC, 3, new byte[0]);
    Reader r = VerifiedArtifact.open(data, MAGIC, 1, 5);
    assertEquals(3, r.version());
    r.requireEnd();
  }

  // --- header: negative ------------------------------------------------------------------------

  @Test
  void rejectsBadMagic() {
    byte[] data = artifact(0xDEADBEEF, 1, new byte[0]);
    assertThrows(FormatException.class, () -> VerifiedArtifact.open(data, MAGIC, 1, 1));
  }

  @Test
  void rejectsVersionOutOfRange() {
    byte[] below = artifact(MAGIC, 0, new byte[0]);
    byte[] above = artifact(MAGIC, 9, new byte[0]);
    assertThrows(FormatException.class, () -> VerifiedArtifact.open(below, MAGIC, 1, 5));
    assertThrows(FormatException.class, () -> VerifiedArtifact.open(above, MAGIC, 1, 5));
  }

  @Test
  void rejectsTruncatedHeader() {
    assertThrows(FormatException.class, () -> VerifiedArtifact.open(new byte[] {1, 2, 3}, MAGIC, 1, 1));
    assertThrows(FormatException.class, () -> VerifiedArtifact.open(new byte[0], MAGIC, 1, 1));
  }

  // --- bounded reads: negative -----------------------------------------------------------------

  @Test
  void rejectsShortBodyRead() {
    byte[] data = artifact(MAGIC, 1, new byte[] {0, 0}); // only 2 body bytes
    Reader r = assertOpen(data);
    assertThrows(FormatException.class, r::readInt); // needs 4, has 2
  }

  @Test
  void rejectsOversizeDeclaredLengthWithoutAllocating() {
    // A payload whose u16 length prefix (0xFFFF) far exceeds the bytes present.
    byte[] data = artifact(MAGIC, 1, new byte[] {(byte) 0xFF, (byte) 0xFF, 1, 2, 3});
    Reader r = assertOpen(data);
    // readShortString must reject the 65535 length against the 3 remaining bytes — no huge alloc.
    assertThrows(FormatException.class, () -> r.readShortString(70_000));
  }

  @Test
  void readBytesRejectsNegativeAndOverlongLengths() {
    byte[] data = artifact(MAGIC, 1, new byte[] {1, 2, 3, 4});
    Reader r = assertOpen(data);
    assertThrows(FormatException.class, () -> r.readBytes(-1));
    assertThrows(FormatException.class, () -> r.readBytes(1_000_000));
  }

  @Test
  void requireEndRejectsTrailingBytes() {
    byte[] data = artifact(MAGIC, 1, new byte[] {1, 2, 3, 4, 5, 6});
    Reader r = assertOpen(data);
    assertThrows(
        FormatException.class,
        () -> {
          r.readInt(); // consumes 4 of 6 body bytes
          r.requireEnd(); // 2 left → reject
        });
  }

  // --- checked arithmetic ----------------------------------------------------------------------

  @Test
  void checkedRegionComputesAndDetectsOverflow() throws FormatException {
    assertEquals(8 + 3 * 24, VerifiedArtifact.checkedRegion(8, 3, 24));
    // count * recordBytes overflows a long.
    assertThrows(
        FormatException.class,
        () -> VerifiedArtifact.checkedRegion(8, Long.MAX_VALUE, 2));
    assertThrows(FormatException.class, () -> VerifiedArtifact.checkedRegion(8, -1, 24));
  }

  @Test
  void requireCountEnforcesBounds() throws FormatException {
    assertEquals(5, VerifiedArtifact.requireCount(5, 10));
    assertThrows(FormatException.class, () -> VerifiedArtifact.requireCount(-1, 10));
    assertThrows(FormatException.class, () -> VerifiedArtifact.requireCount(11, 10));
  }

  // --- checksum --------------------------------------------------------------------------------

  @Test
  void crc32RoundTripVerifies() throws FormatException {
    byte[] body = artifact(MAGIC, 2, payload(7, 700L, "cksum"));
    byte[] signed = VerifiedArtifact.appendCrc32(body);
    Reader r = VerifiedArtifact.openWithCrc32(signed, MAGIC, 1, 5);
    assertEquals(2, r.version());
    assertEquals(7, r.readInt());
    assertEquals(700L, r.readLong());
    assertEquals("cksum", r.readShortString(16));
    r.requireEnd();
  }

  @Test
  void crc32MismatchIsRejected() {
    byte[] body = artifact(MAGIC, 2, payload(7, 700L, "cksum"));
    byte[] signed = VerifiedArtifact.appendCrc32(body);
    signed[10] ^= 0x01; // flip a body byte after the header
    assertThrows(FormatException.class, () -> VerifiedArtifact.openWithCrc32(signed, MAGIC, 1, 5));
  }

  @Test
  void crc32RejectsTooShortForChecksum() {
    assertThrows(
        FormatException.class,
        () -> VerifiedArtifact.openWithCrc32(new byte[] {1, 2, 3, 4}, MAGIC, 1, 5));
  }

  // --- requireBasename path guard --------------------------------------------------------------

  @Test
  void requireBasenameAcceptsBareName(@TempDir Path root) throws FormatException {
    Path resolved = VerifiedArtifact.requireBasename("run-000007.idx", root);
    assertEquals(root.toAbsolutePath().normalize().resolve("run-000007.idx"), resolved);
  }

  @Test
  void requireBasenameRejectsTraversalAbsoluteAndSeparators(@TempDir Path root) {
    for (String bad :
        new String[] {
          "..", ".", "", "   ", "../etc/passwd", "a/b", "sub/run.idx", "..\\..\\x", "/abs/path"
        }) {
      assertThrows(
          FormatException.class,
          () -> VerifiedArtifact.requireBasename(bad, root),
          "should reject name: '" + bad + "'");
    }
  }

  private static Reader assertOpen(byte[] data) {
    try {
      return VerifiedArtifact.open(data, MAGIC, 1, 1);
    } catch (FormatException e) {
      throw new AssertionError("expected a valid header", e);
    }
  }

  @Test
  void appendCrc32DoesNotMutateInput() {
    byte[] body = {1, 2, 3, 4};
    byte[] copy = body.clone();
    byte[] signed = VerifiedArtifact.appendCrc32(body);
    assertArrayEquals(copy, body); // input untouched
    assertEquals(body.length + 4, signed.length);
  }
}
