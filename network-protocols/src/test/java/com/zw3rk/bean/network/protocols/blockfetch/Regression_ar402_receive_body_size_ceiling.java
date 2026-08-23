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
package com.zw3rk.bean.network.protocols.blockfetch;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (AR4-02): the receive path decoded the header's {@code block_body_size} and discarded
 * it — there was no ceiling anywhere off the forge path, so an adversarial slot leader could sign a
 * header declaring an oversized body and bean would adopt it while every stock node rejects at
 * Praos header validation ({@code bhviewBSize <= maxBodySize}). {@link FetchedBlockVerifier} now
 * enforces the same declared-size ≤ {@code maxBlockBodySize} rule, gated (0 ⇒ unenforced).
 */
final class Regression_ar402_receive_body_size_ceiling {

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  /** A Conway header declaring {@code block_body_size = declaredBodySize} at field 6. */
  private static byte[] conwayHeader(long declaredBodySize, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(17)
        .writeUInt(1700)
        .writeBytes(filled(32, 0x01))
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(declaredBodySize) // 6 block_body_size
        .writeBytes(bodyHash)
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

  private static byte[] conwayBlock(byte[] header, List<byte[]> segments) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] seg : segments) {
      w.writeEncoded(seg);
    }
    return w.toByteArray();
  }

  private static byte[] fetchedFor(long declaredBodySize) {
    byte[] header = conwayHeader(declaredBodySize, bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    return new CborWriter().writeCborInCbor(raw).toByteArray();
  }

  private static BlockView viewOf(long declaredBodySize) {
    byte[] header = conwayHeader(declaredBodySize, bodyHashOf(EMPTY_BODY));
    return BlockView.decode(conwayBlock(header, EMPTY_BODY));
  }

  /** (−) A header declaring a body larger than maxBlockBodySize is rejected (BlockSizeTooLarge). */
  @Test
  void oversizedDeclaredBodyIsRejected() {
    BlockView view = viewOf(5_000);
    assertThrows(
        ProtocolException.class,
        () ->
            FetchedBlockVerifier.verify(
                fetchedFor(5_000), view.header(), Point.at(1700, view.headerHash()), 4_096),
        "declared 5000 > max 4096 must be rejected");
  }

  /** (+) A header within the ceiling is accepted. */
  @Test
  void withinCeilingIsAccepted() {
    BlockView view = viewOf(3_000);
    assertDoesNotThrow(
        () ->
            FetchedBlockVerifier.verify(
                fetchedFor(3_000), view.header(), Point.at(1700, view.headerHash()), 4_096),
        "declared 3000 ≤ max 4096 is accepted");
  }

  /** (+) maxBlockBodySize = 0 disables the ceiling (unwired/tool path) — accepts any size. */
  @Test
  void zeroCeilingIsUnenforced() {
    BlockView view = viewOf(9_000_000);
    assertDoesNotThrow(
        () ->
            FetchedBlockVerifier.verify(
                fetchedFor(9_000_000), view.header(), Point.at(1700, view.headerHash()), 0),
        "a 0 ceiling is not enforced");
  }
}
