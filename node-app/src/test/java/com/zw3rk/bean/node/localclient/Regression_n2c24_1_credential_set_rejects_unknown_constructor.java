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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.Arrays;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * N2C24-1 (LOW) — {@link StakingQueryCodec#decodeCredentialSet} accepted any CBOR unsigned integer
 * as the credential constructor and any array length as the credential tuple: constructor tag
 * {@code 2} silently decoded as a key hash (a script credential an attacker names {@code [2, h28]}
 * would match key-hash queries it must not match), and a bloated tag such as {@code 1L << 32}
 * passed the same way.
 *
 * <p>The fix pins the wire shape to the ledger's {@code Credential}: a 2-element array whose head
 * is {@code 0} (key hash) or {@code 1} (script hash); anything else throws {@link
 * IllegalArgumentException}.
 */
final class Regression_n2c24_1_credential_set_rejects_unknown_constructor {

  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /** {@code [tag, h28]} wrapped in a 1-element set argument. */
  private static byte[] setOf(long tag, byte[] hash) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeBytes(hash)
        .toByteArray();
  }

  // ------------------------------------------------------------------- minus (fail pre-fix)

  @Test
  void constructorTag2IsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> StakingQueryCodec.decodeCredentialSet(setOf(2, h28(0xaa))),
        "tag 2 is neither a key hash (0) nor a script hash (1)");
  }

  @Test
  void constructorTagAbove32BitsIsRejected() {
    assertThrows(
        IllegalArgumentException.class,
        () -> StakingQueryCodec.decodeCredentialSet(setOf(1L << 32, h28(0xaa))),
        "a bloated constructor tag must not decode as a credential");
  }

  @Test
  void threeElementCredentialArrayIsRejected() {
    byte[] arg =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeBytes(h28(0xaa))
            .writeUInt(0)
            .toByteArray();
    assertThrows(
        IllegalArgumentException.class,
        () -> StakingQueryCodec.decodeCredentialSet(arg),
        "[0, h28, 0] is not a 2-element Credential tuple");
  }

  // ------------------------------------------------------------------- plus (valid shapes)

  @Test
  void constructorTags0And1Decode() {
    byte[] arg =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(h28(0xaa))
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(h28(0xbb))
            .toByteArray();
    Set<Credential> creds = StakingQueryCodec.decodeCredentialSet(arg);
    assertEquals(2, creds.size());
    assertTrue(creds.contains(Credential.keyHash(h28(0xaa))));
    assertTrue(creds.contains(Credential.scriptHash(h28(0xbb))));
  }

  @Test
  void constructorTags0And1DecodeBehindSetTag258() {
    byte[] arg =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(h28(0xaa))
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(h28(0xbb))
            .toByteArray();
    Set<Credential> creds = StakingQueryCodec.decodeCredentialSet(arg);
    assertEquals(Set.of(Credential.keyHash(h28(0xaa)), Credential.scriptHash(h28(0xbb))), creds);
  }
}
