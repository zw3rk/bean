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
 * {@link TxId} — the Cardano transaction id = {@code Blake2b-256(transaction body CBOR)}. The
 * anchor test computes the id from a body against a published Blake2b-256 vector (the same one
 * {@link Blake2bTest} pins), proving {@code TxId.ofBody(x) == Blake2b256(x)} — the identity the
 * D2/D3 cloud fix verifies before serving a body as canonical.
 */
final class TxIdTest {

  // Blake2b-256("abc"), the vector Blake2bTest pins — used here as a stand-in "tx body".
  private static final String BLAKE2B256_ABC =
      "bddd813c634239723171ef3fee98579b94964e3bb1cb3e427262c8c068d52319";

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.US_ASCII);
  }

  // --- the known-vector anchor: txid = Blake2b-256(body) ---

  @Test
  void ofBodyIsBlake2b256OfTheBody() {
    TxId id = TxId.ofBody(ascii("abc"));
    assertEquals(BLAKE2B256_ABC, id.toHex());
    assertEquals(32, id.length());
    // Independently: it must equal Blake2b-256 of the same body computed directly.
    assertArrayEquals(Blake2b.hash256(ascii("abc")), id.toBytes());
  }

  @Test
  void ofBodyEqualsOfHashOfTheComputedDigest() {
    byte[] body = ascii("the quick brown fox");
    assertEquals(TxId.ofBody(body), TxId.ofHash(Blake2b.hash256(body)));
  }

  @Test
  void distinctBodiesGiveDistinctIds() {
    assertFalse(TxId.ofBody(ascii("a")).equals(TxId.ofBody(ascii("b"))));
  }

  // --- the D2/D3 verified-bit primitive ---

  @Test
  void bodyMatchesTrueForTheGenuineId() {
    byte[] body = ascii("hello");
    byte[] claimed = Blake2b.hash256(body);
    assertTrue(TxId.bodyMatches(body, claimed));
  }

  @Test
  void bodyMatchesFalseForAPoisonedId() {
    byte[] body = ascii("hello");
    byte[] wrong = Blake2b.hash256(body);
    wrong[0] ^= 0xFF; // one-bit tamper — a poisoned body under a genuine-looking key
    assertFalse(TxId.bodyMatches(body, wrong));
  }

  @Test
  void bodyMatchesFalseForWrongLengthOrNullClaim() {
    byte[] body = ascii("hello");
    assertFalse(TxId.bodyMatches(body, new byte[31]));
    assertFalse(TxId.bodyMatches(body, null));
  }

  // --- value semantics inherited from ContentBytes ---

  @Test
  void ofHashDefensivelyCopies() {
    byte[] raw = Blake2b.hash256(ascii("x"));
    byte[] snapshot = raw.clone();
    TxId id = TxId.ofHash(raw);
    raw[0] ^= 0xFF;
    assertArrayEquals(snapshot, id.toBytes());
  }

  @Test
  void ofHashRejectsWrongLength() {
    assertThrows(IllegalArgumentException.class, () -> TxId.ofHash(new byte[31]));
    assertThrows(IllegalArgumentException.class, () -> TxId.ofHash(new byte[33]));
  }

  @Test
  void rejectsNull() {
    assertThrows(NullPointerException.class, () -> TxId.ofBody(null));
    assertThrows(NullPointerException.class, () -> TxId.ofHash(null));
  }

  @Test
  void usableAsMapKey() {
    java.util.Map<TxId, String> m = new java.util.HashMap<>();
    m.put(TxId.ofBody(ascii("abc")), "tx");
    assertEquals("tx", m.get(TxId.fromHex(BLAKE2B256_ABC)));
  }
}
