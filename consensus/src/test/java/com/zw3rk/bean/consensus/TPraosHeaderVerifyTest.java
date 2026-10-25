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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * Verify the opcert + KES signature of a real Preview Alonzo (TPraos) header (M8.2) — real crypto
 * on real data, using bean's existing {@link com.zw3rk.bean.crypto.OperationalCert} + {@link
 * com.zw3rk.bean.crypto.Sum6Kes}. Preview's shelley-genesis: slotsPerKESPeriod=129600,
 * maxKESEvolutions=62.
 */
final class TPraosHeaderVerifyTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final int MAX_KES_EVOLUTIONS = 62;

  private static byte[] header(String name) throws IOException {
    try (InputStream in = TPraosHeaderVerifyTest.class.getResourceAsStream("/header/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture /header/" + name + " not found");
      }
      return in.readAllBytes();
    }
  }

  @Test
  void verifiesRealAlonzoHeaderOpcertAndKes() throws IOException {
    // The cold key authorised the hot KES key, and the hot key's KES signature over the header_body
    // verifies — on a real Preview Alonzo block. Strong: real KES/Ed25519 crypto on real bytes.
    assertTrue(
        TPraosHeaderVerify.verifyKesAndOpcert(
            header("preview-alonzo-header.cbor"), SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS));
    assertTrue(
        TPraosHeaderVerify.verifyKesAndOpcert(
            header("preview-alonzo-header-1.cbor"), SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS));
  }

  @Test
  void rejectsATamperedHeader() throws IOException {
    // Flip a value byte inside issuer_vkey (offset ~20, well within the 32-byte key): the structure
    // still decodes, but the opcert/KES no longer verify over the changed header_body.
    byte[] h = header("preview-alonzo-header.cbor");
    h[20] ^= 0x01;
    assertFalse(TPraosHeaderVerify.verifyKesAndOpcert(h, SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS));
  }

  @Test
  void malformedHeadersReturnFalseInsteadOfThrowing() throws IOException {
    byte[] real = header("preview-alonzo-header.cbor");
    assertFalse(
        TPraosHeaderVerify.verifyKesAndOpcert(null, SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS),
        "null input is not a verdict");
    assertFalse(
        TPraosHeaderVerify.verifyKesAndOpcert(
            new byte[0], SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS),
        "empty input is not a verdict");
    assertFalse(
        TPraosHeaderVerify.verifyKesAndOpcert(
            new byte[] {(byte) 0x82}, SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS),
        "truncated CBOR is not a verdict");
    assertDoesNotThrow(
        () -> TPraosHeaderVerify.verifyKesAndOpcert(real, 0, MAX_KES_EVOLUTIONS),
        "a non-positive slotsPerKesPeriod must fail closed, never divide by zero");
    assertFalse(
        TPraosHeaderVerify.verifyKesAndOpcert(real, 0, MAX_KES_EVOLUTIONS),
        "a non-positive slotsPerKesPeriod is not a verdict");
    assertFalse(
        TPraosHeaderVerify.verifyKesAndOpcert(real, SLOTS_PER_KES_PERIOD, 0),
        "a non-positive maxKesEvolutions is not a verdict");
    assertFalse(
        TPraosHeaderVerify.verifyKesAndOpcert(real, -129_600, -62),
        "negative KES parameters are not a verdict");
  }

  @Test
  void non32ByteHotVkeyReturnsFalseInsteadOfThrowing() throws IOException {
    // Shorten the opcert hot-vkey length prefix (0x58 0x20 -> 0x58 0x1F) of a real header: the
    // decoder then reads a 31-byte hot key and the shifted tail fails closed (the OperationalCert
    // length check, or an adjacent structural read, throws into the totality guard).
    byte[] mutated = shortHotKeyHeader();
    assertDoesNotThrow(
        () ->
            TPraosHeaderVerify.verifyKesAndOpcert(
                mutated, SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS));
    assertFalse(
        TPraosHeaderVerify.verifyKesAndOpcert(mutated, SLOTS_PER_KES_PERIOD, MAX_KES_EVOLUTIONS),
        "a 31-byte opcert hot key is malformed, not an exception");
  }

  /**
   * A real preview header whose opcert hot-vkey definite length prefix is shortened by one. The
   * hot-vkey field offset is found by walking the header with a reader (no hand-built CBOR), so the
   * mutation stays byte-exact everywhere else.
   */
  private static byte[] shortHotKeyHeader() throws IOException {
    byte[] h = header("preview-alonzo-header.cbor");
    CborReader r = new CborReader(MemorySegment.ofArray(h));
    r.readArrayHeader(); // [header_body, kes_signature]
    r.readArrayHeader(); // 15-field TPraos body
    r.readUInt(); // blockNo
    r.readUInt(); // slot
    if (r.peekMajorType() == 7) {
      r.readNull(); // genesis prev_hash
    } else {
      r.readByteString(); // prevHash
    }
    r.readByteString(); // issuerVkey
    r.readByteString(); // vrfVkey
    skipVrf(r); // nonceVrf
    skipVrf(r); // leaderVrf
    r.readUInt(); // blockBodySize
    r.readByteString(); // blockBodyHash
    long hotKeyAt = r.position(); // start of the ocert hot-vkey byte string
    assertEquals(
        0x58, Byte.toUnsignedInt(h[(int) hotKeyAt]), "hot vkey must be a definite byte string");
    assertEquals(
        32,
        Byte.toUnsignedInt(h[(int) hotKeyAt + 1]),
        "fixture hot vkey must be 32 bytes for this mutation");
    byte[] mutated = h.clone();
    mutated[(int) hotKeyAt + 1] = 0x1F;
    return mutated;
  }

  private static void skipVrf(CborReader r) {
    r.readArrayHeader(); // [output, proof]
    r.readByteString();
    r.readByteString();
  }
}
