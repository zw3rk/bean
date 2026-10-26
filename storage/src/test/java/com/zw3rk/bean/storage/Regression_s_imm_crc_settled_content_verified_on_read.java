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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression — <b>S-IMM-CRC</b>, the storage-side half: {@link ImmutableDb} served a settled
 * record's bytes back without ever checking them against the identity the index names them by.
 * {@link Segment}'s framing is length prefixes only — no CRC, no digest — and {@link Segment#read}
 * hands the raw bytes straight through, so a media-decay / torn-write bit flip in a settled body
 * was invisible to the store: it opened cleanly (identity prefix and every length field untouched),
 * indexed cleanly, and was served verbatim on every read.
 *
 * <p>Every sibling store in this module already verifies content on the way out — {@code
 * VolatileFragmentStore}'s BVF2 SHA-256, {@code EbTxStore}'s per-record CRC-32, the snapshot base
 * and checkpoint SHA-256s. This pins the same discipline for the settled store, through the
 * caller-supplied verifier seam {@link ImmutableDb.SettledContentVerifier} (the shape {@link
 * ChainDb.VolatileRecoveryValidator} already established: the era-aware binding of bytes to
 * identity lives above this module, which is a ledger- and crypto-free leaf).
 *
 * <ul>
 *   <li><b>(−)</b> a record whose stored bytes have one flipped byte must be REFUSED on read;
 *   <li><b>(+)</b> an intact record reads back byte-identically, and — because verification is
 *       10-30x the read it guards — it runs on the FIRST materialisation only, latched per index
 *       entry, so a repeat read costs exactly what it always did;
 *   <li>and refusal covers every read door: {@code get}, {@code atNumber}, {@code next}, {@code
 *       tip}, {@code durableTip}.
 * </ul>
 */
final class Regression_s_imm_crc_settled_content_verified_on_read {

  @Test
  void aFlippedByteInAStoredRecordIsRefusedOnEveryReadDoor(@TempDir Path dir) throws Exception {
    Fixture fixture = settleTwoBlocks(dir);
    flipOneBodyByte(dir, fixture.bodyOfBlockOne());

    try (ImmutableDb db = new ImmutableDb(dir, fixture.verifier())) {
      StorageException refused =
          assertThrows(
              StorageException.class,
              () -> db.atNumber(1),
              "a settled record whose bytes no longer match the identity they are indexed under"
                  + " must be REFUSED, never returned (S-IMM-CRC)");
      assertTrue(
          refused.getMessage().contains("content verification"),
          "the refusal must name content verification: " + refused.getMessage());
      assertTrue(refused.getMessage().contains("block 1"), "…and the block it refused");

      assertThrows(StorageException.class, () -> db.get(hashFor(1)));
      assertThrows(StorageException.class, () -> db.next(hashFor(0)));
      assertThrows(StorageException.class, db::tip);
      assertThrows(StorageException.class, db::durableTip);

      assertTrue(db.atNumber(0).isPresent(), "the intact neighbour is still served");
    }
  }

  @Test
  void anIntactStoreReadsBackByteIdenticallyAndVerifiesOnFirstReadOnly(@TempDir Path dir)
      throws Exception {
    Fixture fixture = settleTwoBlocks(dir);

    try (ImmutableDb db = new ImmutableDb(dir, fixture.verifier())) {
      for (int n = 0; n < 2; n++) {
        Optional<ImmutableDb.StoredBlock> read = db.atNumber(n);
        assertTrue(read.isPresent());
        assertEquals(n, read.get().blockNo());
        assertEquals(100L + n, read.get().slotNo());
        assertArrayEquals(hashFor(n), read.get().hash());
        assertArrayEquals(fixture.header(n), read.get().header());
        assertArrayEquals(fixture.body(n), read.get().body());
      }
      assertEquals(2L, fixture.verifications.get(), "one verification per block on first read");
      assertEquals(2L, db.bodyReadCount(), "and exactly one body read each — PERF-6 unchanged");

      // Verification is 10-30x the read it guards, so it is LATCHED per index entry: re-reading
      // the same settled block through any door costs nothing beyond the read itself. That is what
      // bounds the BlockFetch preflight's 4096-body pre-scan to one verification per block per
      // process instead of one per request.
      assertArrayEquals(fixture.body(1), db.tip().orElseThrow().body());
      assertArrayEquals(fixture.body(0), db.next(null).orElseThrow().body());
      assertArrayEquals(fixture.body(1), db.get(hashFor(1)).orElseThrow().body());
      assertEquals(2L, fixture.verifications.get(), "…and not re-verified on any later read");
      assertEquals(5L, db.bodyReadCount(), "while every read still materialises the body");
    }
  }

  /**
   * T100 (S3-R7-C1) — the header doors must bind the served header bytes to the indexed identity
   * too: a flipped header byte is REFUSED on {@code atNumberHeader}, {@code getHeader}, {@code
   * nextHeader}, and {@code tipHeader}, while the intact neighbour's header is still served.
   */
  @Test
  void aFlippedByteInAStoredHeaderIsRefusedOnEveryHeaderDoor(@TempDir Path dir) throws Exception {
    Fixture fixture = settleTwoBlocks(dir);
    flipOneHeaderByte(dir, fixture.header(1));

    try (ImmutableDb db = new ImmutableDb(dir, fixture.verifier())) {
      StorageException refused =
          assertThrows(
              StorageException.class,
              () -> db.atNumberHeader(1),
              "a settled header whose bytes no longer match the identity they are indexed under"
                  + " must be REFUSED, never returned (T100)");
      assertTrue(
          refused.getMessage().contains("content verification"),
          "the refusal must name content verification: " + refused.getMessage());
      assertTrue(refused.getMessage().contains("block 1"), "…and the block it refused");

      assertThrows(StorageException.class, () -> db.getHeader(hashFor(1)));
      assertThrows(StorageException.class, () -> db.nextHeader(hashFor(0)));
      assertThrows(StorageException.class, db::tipHeader);

      assertTrue(db.atNumberHeader(0).isPresent(), "the intact neighbour is still served");
      assertArrayEquals(
          fixture.header(0), db.atNumberHeader(0).orElseThrow().header(), "…byte-identically");
    }
  }

  /**
   * The unverified open — bounded diagnostics, offline tooling, and every test that does not wire a
   * verifier — is unchanged: it still serves the bytes it finds. This is the characterisation of
   * the defect S-IMM-CRC records, and the reason the production open must supply a verifier.
   */
  @Test
  void anOpenWithoutAVerifierIsUnchangedAndStillServesTheCorruptBytes(@TempDir Path dir)
      throws Exception {
    Fixture fixture = settleTwoBlocks(dir);
    flipOneBodyByte(dir, fixture.bodyOfBlockOne());

    try (ImmutableDb db = new ImmutableDb(dir)) {
      ImmutableDb.StoredBlock served = db.atNumber(1).orElseThrow();
      assertArrayEquals(hashFor(1), served.hash(), "indexed under its ORIGINAL identity");
      assertFalse(
          java.util.Arrays.equals(fixture.body(1), served.body()),
          "…while the bytes served under it are the corrupted ones");
    }
  }

  // ---- fixture ----------------------------------------------------------------------------------

  /**
   * Two settled records plus a content verifier that binds each record's bytes to its identity, the
   * storage-module stand-in for the production era-aware verifier: it recomputes SHA-256 over
   * {@code hash ‖ header ‖ body} and compares it with the digest captured when the record was
   * appended. Same contract, no ledger or crypto dependency.
   */
  private record Fixture(
      Map<Long, byte[]> digests,
      Map<Long, byte[]> headerDigests,
      Map<Long, byte[]> bytes,
      AtomicLong verifications) {

    ImmutableDb.SettledContentVerifier verifier() {
      return new ImmutableDb.SettledContentVerifier() {
        @Override
        public boolean verify(ImmutableDb.StoredBlock block) {
          verifications.incrementAndGet();
          byte[] expected = digests.get(block.blockNo());
          return expected != null
              && MessageDigest.isEqual(
                  expected, digest(block.hash(), block.header(), block.body()));
        }

        @Override
        public boolean verifyHeader(ImmutableDb.StoredHeader header) {
          verifications.incrementAndGet();
          byte[] expected = headerDigests.get(header.blockNo());
          return expected != null
              && MessageDigest.isEqual(expected, headerDigest(header.hash(), header.header()));
        }
      };
    }

    byte[] header(int blockNo) {
      return bytes.get(headerKey(blockNo));
    }

    byte[] body(int blockNo) {
      return bytes.get(bodyKey(blockNo));
    }

    byte[] bodyOfBlockOne() {
      return body(1);
    }
  }

  private static long headerKey(int blockNo) {
    return 1000L + blockNo;
  }

  private static long bodyKey(int blockNo) {
    return 2000L + blockNo;
  }

  private static Fixture settleTwoBlocks(Path dir) {
    Map<Long, byte[]> digests = new HashMap<>();
    Map<Long, byte[]> headerDigests = new HashMap<>();
    Map<Long, byte[]> bytes = new HashMap<>();
    try (ImmutableDb db = new ImmutableDb(dir)) {
      for (int n = 0; n < 2; n++) {
        byte[] header = headerBytes(n);
        byte[] body = bodyBytes(n);
        bytes.put(headerKey(n), header);
        bytes.put(bodyKey(n), body);
        digests.put((long) n, digest(hashFor(n), header, body));
        headerDigests.put((long) n, headerDigest(hashFor(n), header));
        db.append(n, 100L + n, hashFor(n), header, body);
      }
    }
    return new Fixture(
        Map.copyOf(digests), Map.copyOf(headerDigests), Map.copyOf(bytes), new AtomicLong());
  }

  /** Flip one byte of a record's header in the segment file, leaving every length field intact. */
  private static void flipOneHeaderByte(Path dir, byte[] header) throws IOException {
    Path segment = dir.resolve("seg-00000000.dat");
    byte[] raw = Files.readAllBytes(segment);
    int at = indexOf(raw, header);
    if (at < 0) {
      throw new IllegalStateException("the header is not present verbatim in the segment");
    }
    raw[at + header.length / 2] ^= 0x01;
    Files.write(segment, raw);
  }

  /** Flip one byte of a record's body in the segment file, leaving every length field intact. */
  private static void flipOneBodyByte(Path dir, byte[] body) throws IOException {
    Path segment = dir.resolve("seg-00000000.dat");
    byte[] raw = Files.readAllBytes(segment);
    int at = indexOf(raw, body);
    if (at < 0) {
      throw new IllegalStateException("the body is not present verbatim in the segment");
    }
    raw[at + body.length / 2] ^= 0x01;
    Files.write(segment, raw);
  }

  private static int indexOf(byte[] haystack, byte[] needle) {
    outer:
    for (int i = 0; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }

  private static byte[] digest(byte[] hash, byte[] header, byte[] body) {
    try {
      MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
      sha256.update(hash);
      sha256.update(header);
      sha256.update(body);
      return sha256.digest();
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError("SHA-256 is required by the Java platform", impossible);
    }
  }

  private static byte[] headerDigest(byte[] hash, byte[] header) {
    try {
      MessageDigest sha256 = MessageDigest.getInstance("SHA-256");
      sha256.update(hash);
      sha256.update(header);
      return sha256.digest();
    } catch (NoSuchAlgorithmException impossible) {
      throw new AssertionError("SHA-256 is required by the Java platform", impossible);
    }
  }

  private static byte[] headerBytes(int blockNo) {
    byte[] header = new byte[64];
    java.util.Arrays.fill(header, (byte) (0xA0 + blockNo));
    return header;
  }

  private static byte[] bodyBytes(int blockNo) {
    byte[] body = new byte[512];
    for (int i = 0; i < body.length; i++) {
      body[i] = (byte) (i * 31 + blockNo * 7);
    }
    return body;
  }

  private static byte[] hashFor(int blockNo) {
    byte[] hash = new byte[32];
    hash[0] = (byte) blockNo;
    hash[31] = (byte) (0xF0 + blockNo);
    return hash;
  }
}
