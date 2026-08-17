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
package com.zw3rk.bean.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * {@link BlockId} — the Cardano block/header hash = {@code Blake2b-256(block-header CBOR)}. The
 * hash is computed over the ORIGINAL tag-24-wrapped header bytes the caller supplies (never a
 * re-encoding: with CBOR nested in CBOR the original bytes must be preserved for hashing); this
 * type only guarantees the identity is {@code Blake2b-256} of exactly those bytes.
 */
final class BlockIdTest {

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.US_ASCII);
  }

  @Test
  void ofHeaderIsBlake2b256OfTheHeaderBytes() {
    byte[] header = ascii("abc"); // stand-in header bytes; pins the same Blake2b vector
    BlockId id = BlockId.ofHeader(header);
    assertEquals("bddd813c634239723171ef3fee98579b94964e3bb1cb3e427262c8c068d52319", id.toHex());
    assertEquals(32, id.length());
    assertArrayEquals(Blake2b.hash256(header), id.toBytes());
  }

  @Test
  void ofHeaderEqualsOfHashOfTheComputedDigest() {
    byte[] header = ascii("a conway header body");
    assertEquals(BlockId.ofHeader(header), BlockId.ofHash(Blake2b.hash256(header)));
  }

  @Test
  void headerMatchesTrueForTheGenuineHash() {
    byte[] header = ascii("hdr");
    assertTrue(BlockId.headerMatches(header, Blake2b.hash256(header)));
  }

  @Test
  void headerMatchesFalseForATamperedHash() {
    byte[] header = ascii("hdr");
    byte[] wrong = Blake2b.hash256(header);
    wrong[31] ^= 0xFF;
    assertFalse(BlockId.headerMatches(header, wrong));
    assertFalse(BlockId.headerMatches(header, null));
  }

  @Test
  void aBlockIdNeverEqualsATxIdWithTheSameBytes() {
    byte[] bytes = ascii("abc");
    assertFalse(BlockId.ofHeader(bytes).equals(TxId.ofBody(bytes)));
  }

  @Test
  void ofHashRejectsWrongLength() {
    assertThrows(IllegalArgumentException.class, () -> BlockId.ofHash(new byte[31]));
  }

  @Test
  void rejectsNull() {
    assertThrows(NullPointerException.class, () -> BlockId.ofHeader(null));
    assertThrows(NullPointerException.class, () -> BlockId.ofHash(null));
  }
}
