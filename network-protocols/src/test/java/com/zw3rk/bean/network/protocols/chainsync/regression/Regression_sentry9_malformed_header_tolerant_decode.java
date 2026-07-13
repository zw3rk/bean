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
package com.zw3rk.bean.network.protocols.chainsync.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * SENTRY-9 (2026-07-13 deep review §E): the header follow path was not decode-tolerant like the tx
 * path — a genuinely malformed header CBOR threw out of {@code followChain} and tore down the whole
 * connection (a full reconnect per bad header, dropping in-flight capture). Unknown <em>eras</em>
 * were already handled via the unparsed sentinel; genuinely malformed bytes were not.
 *
 * <p>{@link BlockHeader#tryDecode} makes the decode tolerant: malformed CBOR yields empty (skip),
 * while a valid header — parsed era or unparsed-era sentinel — is returned. Both sentry follow stacks
 * call it and {@code continue} on empty rather than propagating the throw.
 */
final class Regression_sentry9_malformed_header_tolerant_decode {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] conwayHeaderBody(long blockNo, long slot) {
    return new CborWriter()
        .writeArrayHeader(2) // [header_body, body_signature]
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeNull()
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4096)
        .writeBytes(filled(32, 0xEE))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] ns8(int eraIndex, byte[] inner) {
    return new CborWriter().writeArrayHeader(2).writeUInt(eraIndex).writeCborInCbor(inner).toByteArray();
  }

  @Test
  void malformedHeaderCborYieldsEmptyInsteadOfThrowing() {
    // Garbage that is not even a valid CBOR array.
    assertTrue(BlockHeader.tryDecode(new byte[] {0x01, 0x02, 0x03}).isEmpty());
    // A well-formed ns8 envelope claiming Conway but whose inner "header" is a 3-byte string, not the
    // 10-field header_body array — the Praos field reader would throw. tryDecode must swallow it.
    byte[] conwayButGarbageInner =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockHeader.CONWAY_ERA)
            .writeBytes(new byte[] {9, 9, 9})
            .toByteArray();
    assertTrue(
        BlockHeader.tryDecode(conwayButGarbageInner).isEmpty(),
        "a malformed header must be skipped, not thrown (would tear down the follow connection)");
    // Truncated bytes.
    assertTrue(BlockHeader.tryDecode(new byte[0]).isEmpty());
  }

  @Test
  void validHeaderStillDecodes() {
    Optional<BlockHeader> conway =
        BlockHeader.tryDecode(ns8(BlockHeader.CONWAY_ERA, conwayHeaderBody(123L, 456L)));
    assertTrue(conway.isPresent());
    assertTrue(conway.get().isParsed());

    // An unparsed era is a VALID header (era sentinel), not malformed — still returned, just skipped
    // by isParsed() at the call site, exactly as before.
    Optional<BlockHeader> byron =
        BlockHeader.tryDecode(ns8(0, new CborWriter().writeUInt(0).toByteArray()));
    assertTrue(byron.isPresent(), "an unparsed era is not malformed — it decodes to a sentinel");
    assertFalse(byron.get().isParsed());
  }
}
