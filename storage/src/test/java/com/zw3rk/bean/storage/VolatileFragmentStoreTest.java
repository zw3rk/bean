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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.DataOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@link VolatileFragmentStore} on-disk codec — the ≤{@code k} volatile-fragment sidecar for
 * the fast-restart resume (RCA part 2). Positive: a write→read round-trip preserves the anchor and
 * every block byte-exactly. Negative: an absent, wrong-magic, or truncated/corrupt file decodes to
 * {@link Optional#empty()} rather than throwing — a damaged sidecar is ignored, never a hard
 * failure.
 */
final class VolatileFragmentStoreTest {

  private static StoredBlock sb(int n) {
    byte[] hash = new byte[32];
    hash[31] = (byte) n;
    return new StoredBlock(
        n, 100L * n, hash, new byte[] {(byte) (n + 10)}, new byte[] {(byte) n, (byte) (n + 1)});
  }

  @Test
  void roundTripsAnchorAndBlocksByteExact(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    byte[] anchor = new byte[] {9, 8, 7};
    List<StoredBlock> blocks = List.of(sb(3), sb(4), sb(5));
    VolatileFragmentStore.write(file, anchor, blocks);

    Optional<VolatileFragmentStore.Loaded> loaded = VolatileFragmentStore.read(file);
    assertTrue(loaded.isPresent());
    assertArrayEquals(anchor, loaded.get().anchorHash());
    assertEquals(3, loaded.get().blocks().size());
    for (int i = 0; i < blocks.size(); i++) {
      StoredBlock in = blocks.get(i);
      StoredBlock out = loaded.get().blocks().get(i);
      assertEquals(in.blockNo(), out.blockNo());
      assertEquals(in.slotNo(), out.slotNo());
      assertArrayEquals(in.hash(), out.hash());
      assertArrayEquals(in.header(), out.header());
      assertArrayEquals(in.body(), out.body());
    }
  }

  @Test
  void anEmptyFragmentRoundTripsAsAValidEmptyFile(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[0], List.of());
    Optional<VolatileFragmentStore.Loaded> loaded = VolatileFragmentStore.read(file);
    assertTrue(loaded.isPresent(), "an empty fragment is a valid (count 0) file, not an error");
    assertEquals(0, loaded.get().anchorHash().length);
    assertTrue(loaded.get().blocks().isEmpty());
  }

  @Test
  void readsLegacyBvf1WithinTheCurrentBlockBound(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    writeLegacyBvf1(file, new byte[] {5}, List.of(sb(3), sb(4)));

    assertTrue(
        VolatileFragmentStore.read(file, 1).isEmpty(),
        "the current caller-supplied block bound also applies to BVF1");
    VolatileFragmentStore.Loaded loaded = VolatileFragmentStore.read(file, 2).orElseThrow();
    assertArrayEquals(new byte[] {5}, loaded.anchorHash());
    assertEquals(2, loaded.blocks().size());
    assertArrayEquals(sb(4).body(), loaded.blocks().get(1).body());
  }

  @Test
  void rejectsAnOversizedLegacyBvf1FieldBeforeAllocation(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    try (DataOutputStream out =
        new DataOutputStream(
            Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
      out.writeInt(0x42564631); // "BVF1"
      out.writeInt(1);
      out.writeInt(100_000_001); // one byte beyond the production per-field allocation bound
    }

    assertTrue(VolatileFragmentStore.read(file, 2).isEmpty());
  }

  @Test
  void reWriteReplacesInPlace(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[] {1}, List.of(sb(1), sb(2)));
    VolatileFragmentStore.write(file, new byte[] {2}, List.of(sb(7))); // atomic replace
    Optional<VolatileFragmentStore.Loaded> loaded = VolatileFragmentStore.read(file);
    assertTrue(loaded.isPresent());
    assertArrayEquals(new byte[] {2}, loaded.get().anchorHash());
    assertEquals(1, loaded.get().blocks().size());
    assertEquals(7, loaded.get().blocks().get(0).blockNo());
  }

  @Test
  void anAbsentFileDecodesToEmpty(@TempDir Path dir) {
    assertTrue(VolatileFragmentStore.read(dir.resolve("nope")).isEmpty());
  }

  @Test
  void aWrongMagicFileDecodesToEmpty(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    Files.write(file, new byte[] {0, 0, 0, 0, 1, 2, 3, 4}); // not the BVF1 magic
    assertTrue(VolatileFragmentStore.read(file).isEmpty(), "a foreign/garbage file is ignored");
  }

  @Test
  void aTruncatedFileDecodesToEmpty(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[] {5}, List.of(sb(1), sb(2), sb(3)));
    byte[] full = Files.readAllBytes(file);
    Files.write(file, java.util.Arrays.copyOf(full, full.length / 2)); // crash-truncated tail
    assertTrue(
        VolatileFragmentStore.read(file).isEmpty(),
        "a truncated tail is ignored (the whole sidecar), never a partial/throwing read");
  }

  @Test
  void aParseValidBodyMutationInvalidatesTheWholeFragment(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[] {5}, List.of(sb(1), sb(2)));
    byte[] encoded = Files.readAllBytes(file);
    encoded[encoded.length - 1] ^= 1;
    Files.write(file, encoded);

    assertTrue(
        VolatileFragmentStore.read(file).isEmpty(),
        "an integrity failure must discard the exact persisted suffix");
  }

  /** CN70 (+): an undamaged sidecar salvages to exactly what the verified read returns. */
  @Test
  void salvagingAnIntactFragmentEqualsTheVerifiedRead(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[] {5}, List.of(sb(1), sb(2), sb(3)));
    assertEquals(3, VolatileFragmentStore.readSalvaging(file, 10).orElseThrow().blocks().size());
  }

  /** CN70 (-, regression): a digest mismatch keeps every block before the first bad one. */
  @Test
  void salvagingAfterADigestMismatchKeepsTheDecodableBlocks(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[] {5}, List.of(sb(1), sb(2), sb(3)));
    byte[] encoded = Files.readAllBytes(file);
    encoded[encoded.length - 1] ^= 1; // parse-valid mutation inside the last block's body
    Files.write(file, encoded);
    assertTrue(VolatileFragmentStore.read(file).isEmpty(), "the verified read still refuses it");

    VolatileFragmentStore.Loaded salvaged = VolatileFragmentStore.readSalvaging(file, 10).orElseThrow();
    assertEquals(3, salvaged.blocks().size(), "structurally decodable; the caller re-validates");
    assertArrayEquals(new byte[] {5}, salvaged.anchorHash());
  }

  /** CN70 (-): a truncated record loses only itself and what follows. */
  @Test
  void salvagingATruncatedFileKeepsTheCompleteRecordsBeforeTheCut(@TempDir Path dir)
      throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[] {5}, List.of(sb(1), sb(2), sb(3)));
    byte[] encoded = Files.readAllBytes(file);
    Files.write(file, java.util.Arrays.copyOf(encoded, encoded.length - 5));
    assertTrue(VolatileFragmentStore.read(file).isEmpty());

    List<StoredBlock> kept = VolatileFragmentStore.readSalvaging(file, 10).orElseThrow().blocks();
    assertEquals(2, kept.size());
    assertEquals(2, kept.get(1).blockNo());
  }

  @Test
  void salvagingANonexistentOrForeignFileIsEmpty(@TempDir Path dir) throws Exception {
    assertTrue(VolatileFragmentStore.readSalvaging(dir.resolve("nope"), 10).isEmpty());
    Path foreign = dir.resolve("foreign");
    Files.write(foreign, new byte[] {1, 2, 3, 4, 5, 6, 7, 8, 9});
    assertTrue(VolatileFragmentStore.readSalvaging(foreign, 10).isEmpty());
  }

  @Test
  void anIntegrityProtectedFragmentStillRoundTrips(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[] {5}, List.of(sb(1), sb(2)));

    Optional<VolatileFragmentStore.Loaded> loaded = VolatileFragmentStore.read(file);
    assertTrue(loaded.isPresent());
    assertEquals(2, loaded.orElseThrow().blocks().size());
    assertArrayEquals(sb(2).body(), loaded.orElseThrow().blocks().get(1).body());
  }

  @Test
  void blockCountIsBoundedBeforeFragmentMaterialization(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[] {5}, List.of(sb(1), sb(2)));

    assertTrue(VolatileFragmentStore.read(file, 1).isEmpty());
    assertEquals(2, VolatileFragmentStore.read(file, 2).orElseThrow().blocks().size());
  }

  @Test
  void trailingBytesInvalidateTheWholeFragment(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[] {5}, List.of(sb(1)));
    Files.write(file, new byte[] {99}, java.nio.file.StandardOpenOption.APPEND);

    assertTrue(VolatileFragmentStore.read(file).isEmpty());
  }

  @Test
  void checksumPatchLandsAtOffsetEightAndIsVerifiedOnRead(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("vf");
    VolatileFragmentStore.write(file, new byte[] {5}, List.of(sb(1), sb(2)));

    // The checksum patch loop is the only writer of bytes [8, 40): recompute the digest over
    // the body (everything past the 8-byte magic/version plus the 32-byte tag slot) and pin it
    // to exactly that region, so a stalled or partial patch write cannot silently shift or
    // truncate the integrity tag.
    byte[] raw = Files.readAllBytes(file);
    java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
    digest.update(raw, 40, raw.length - 40);
    byte[] expected = digest.digest();
    byte[] patched = java.util.Arrays.copyOfRange(raw, 8, 40);
    assertArrayEquals(expected, patched, "the digest patch lands at offset 8, 32 bytes");

    // ... and a single flipped bit in the patched region invalidates the whole fragment.
    byte[] corrupt = raw.clone();
    corrupt[20] ^= 0x01;
    Files.write(file, corrupt);
    assertTrue(VolatileFragmentStore.read(file).isEmpty(), "a damaged checksum tag is not trusted");
  }

  private static void writeLegacyBvf1(Path file, byte[] anchorHash, List<StoredBlock> blocks)
      throws Exception {
    try (DataOutputStream out =
        new DataOutputStream(
            Files.newOutputStream(file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE))) {
      out.writeInt(0x42564631); // "BVF1"
      out.writeInt(1);
      writeLegacyBytes(out, anchorHash);
      out.writeInt(blocks.size());
      for (StoredBlock block : blocks) {
        out.writeLong(block.blockNo());
        out.writeLong(block.slotNo());
        writeLegacyBytes(out, block.hash());
        writeLegacyBytes(out, block.header());
        writeLegacyBytes(out, block.body());
      }
    }
  }

  private static void writeLegacyBytes(DataOutputStream out, byte[] bytes) throws Exception {
    out.writeInt(bytes.length);
    out.write(bytes);
  }
}
