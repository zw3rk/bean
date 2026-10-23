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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code CON9-1}: {@link LeiosCert} neither enforced the {@code
 * maxLeiosCertSignersBytes = 8192} cap nor accepted the indefinite-length 2-element CBOR array form
 * ({@code 0x9f ... 0xff}) the upstream decoder takes.
 */
final class Regression_con9_1_leios_cert_signers_cap_and_indefinite_array {

  private static byte[] sig48() {
    byte[] b = new byte[48];
    Arrays.fill(b, (byte) 0xAB);
    return b;
  }

  @Test
  void constructorRejectsSignersBeyondTheCap() {
    // (-) pre-fix the constructor accepted any non-empty bitfield; (+) it stops at 8192 bytes.
    assertThrows(IllegalArgumentException.class, () -> new LeiosCert(new byte[8193], sig48()));
  }

  @Test
  void decodeRejectsSignersBeyondTheCapAsCborError() {
    // (-) pre-fix decode accepted the 8193-byte bitfield; (+) it surfaces a CborException.
    byte[] wire =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(new byte[8193])
            .writeBytes(sig48())
            .toByteArray();
    assertThrows(CborException.class, () -> LeiosCert.decode(wire));
  }

  @Test
  void decodeAcceptsIndefiniteLengthTwoElementArray() {
    // (-) pre-fix the 0x9f form threw; (+) it decodes to the same cert as the definite form.
    byte[] signers = LeiosCert.bitfield(9, java.util.List.of(0, 8));
    byte[] wire =
        new CborWriter()
            .beginIndefiniteArray()
            .writeBytes(signers)
            .writeBytes(sig48())
            .writeBreak()
            .toByteArray();
    LeiosCert back = LeiosCert.decode(wire);
    assertArrayEquals(signers, back.signers());
    assertArrayEquals(sig48(), back.aggregatedSignature());
  }

  @Test
  void capBoundaryAndDefiniteFormStillHold() {
    // (+) valid behaviour on both sides of the fix: exactly 8192 bytes is accepted, the
    // definite 2-element form round-trips, and junk arities still fail.
    LeiosCert cert = new LeiosCert(new byte[8192], sig48());
    assertEquals(8192, cert.signers().length);
    assertEquals(cert, LeiosCert.decode(cert.encode()));
    assertThrows(
        CborException.class,
        () ->
            LeiosCert.decode(
                new CborWriter()
                    .writeArrayHeader(3)
                    .writeBytes(new byte[] {1})
                    .writeBytes(sig48())
                    .writeUInt(0)
                    .toByteArray()));
  }
}
