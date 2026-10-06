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
package com.zw3rk.bean.node;

import static com.zw3rk.bean.node.BlockFixtures.bodyHashOf;
import static com.zw3rk.bean.node.BlockFixtures.conwayBlock;
import static com.zw3rk.bean.node.BlockFixtures.conwayHeader;
import static com.zw3rk.bean.node.BlockFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A fetched Conway block whose transaction holds a chunked (indefinite-length) byte string in a
 * typed position is refused by the follow path's decode, as cardano-ledger-binary refuses it below
 * decoder version 12 ({@code Decoding/Decoder.hs:358-363} at {@code a8202cd7f3}). The body hash is
 * correct: the sender chose the header, so the hash proves nothing about the string form. The
 * definite twin of the same block passes. Hand-built; mirrors {@code
 * conway:transaction_input/invalid-zap-0/00002-521f68ad5c2fac17}.
 */
final class ChunkedStringsFetchedBlockTest {

  /** A one-transaction body segment list: input tx id definite or {@code 5f <16> <16> ff}. */
  private static List<byte[]> segments(boolean chunked) {
    byte[] txId = filled(32, 0x20);
    CborWriter body = new CborWriter().writeArrayHeader(1).writeMapHeader(3);
    body.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2);
    if (chunked) {
      body.writeEncoded(new byte[] {0x5f})
          .writeBytes(java.util.Arrays.copyOfRange(txId, 0, 16))
          .writeBytes(java.util.Arrays.copyOfRange(txId, 16, 32))
          .writeEncoded(new byte[] {(byte) 0xff});
    } else {
      body.writeBytes(txId);
    }
    body.writeUInt(0);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(29, 0x61))
        .writeUInt(1);
    body.writeUInt(2).writeUInt(1);
    return List.of(
        body.toByteArray(),
        new byte[] {(byte) 0x81, (byte) 0xa0},
        new byte[] {(byte) 0xa0},
        new byte[] {(byte) 0x80});
  }

  @Test
  void aFetchedBlockWithAChunkedTypedStringIsRefusedAndItsDefiniteTwinIsNot() {
    for (boolean chunked : new boolean[] {false, true}) {
      List<byte[]> segs = segments(chunked);
      int size = segs.stream().mapToInt(s -> s.length).sum();
      byte[] header = conwayHeader(42, size, bodyHashOf(segs));
      byte[] raw = conwayBlock(header, segs);
      byte[] hash = Blake2b.hash256(header);
      if (chunked) {
        assertThrows(
            CborException.class,
            () -> NodeFollower.validateFetchedBlock(raw, hash, Point.at(42, hash)));
      } else {
        assertEquals(
            1,
            NodeFollower.validateFetchedBlock(raw, hash, Point.at(42, hash))
                .body()
                .transactions()
                .size());
      }
    }
  }
}
