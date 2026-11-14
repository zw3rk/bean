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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * HC56: the capture transport's single-point {@code fetchBlock} returned the first block a peer
 * sent for a named point with no check at all — every other ingestion path binds a fetched block to
 * the header that named it ({@code FetchedBlockVerifier}). The peer's answer must now hash to the
 * requested point and carry the body its header commits to.
 */
final class Regression_hc56_capture_fetch_binds_the_block_to_its_point {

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

  /** A Conway header in the FetchedBlockVerifierTest shape. */
  private static byte[] conwayHeader(long blockNo, long slot, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(filled(32, 0x01))
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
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

  private static final byte[] HEADER = conwayHeader(17, 1700, bodyHashOf(EMPTY_BODY));
  private static final byte[] BLOCK = conwayBlock(HEADER, EMPTY_BODY);
  private static final byte[] HASH = BlockView.decode(BLOCK).headerHash();

  @Test
  void theBlockThePointNamesIsReturnedAsFetched() {
    byte[] wrapped = new CborWriter().writeCborInCbor(BLOCK).toByteArray();
    assertArrayEquals(
        wrapped,
        OutboundN2nCaptureTransport.verifiedSinglePointFetch(
                N2nResponderSession.Point.at(1700, HASH), List.of(wrapped))
            .orElseThrow());
    assertTrue(
        OutboundN2nCaptureTransport.verifiedSinglePointFetch(
                N2nResponderSession.Point.at(1700, HASH), List.of())
            .isEmpty(),
        "no block from the peer is still empty");
  }

  @Test
  void aBlockForAnotherPointIsRefused() {
    byte[] otherHash = HASH.clone();
    otherHash[0] ^= 1;
    assertThrows(
        ProtocolException.class,
        () ->
            OutboundN2nCaptureTransport.verifiedSinglePointFetch(
                N2nResponderSession.Point.at(1700, otherHash), List.of(BLOCK)),
        "the header does not hash to the point asked for");
    assertThrows(
        ProtocolException.class,
        () ->
            OutboundN2nCaptureTransport.verifiedSinglePointFetch(
                N2nResponderSession.Point.at(1701, HASH), List.of(BLOCK)),
        "the header's slot is not the point's");
  }

  @Test
  void aBodyTheHeaderDoesNotCommitToIsRefused() {
    List<byte[]> tampered =
        List.of(
            new byte[] {(byte) 0x81, (byte) 0xA0},
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0xA0},
            new byte[] {(byte) 0x80});
    assertThrows(
        ProtocolException.class,
        () ->
            OutboundN2nCaptureTransport.verifiedSinglePointFetch(
                N2nResponderSession.Point.at(1700, HASH), List.of(conwayBlock(HEADER, tampered))));
  }

  @Test
  void garbageAndExtraBlocksAreRefused() {
    assertThrows(
        ProtocolException.class,
        () ->
            OutboundN2nCaptureTransport.verifiedSinglePointFetch(
                N2nResponderSession.Point.at(1700, HASH), List.of(new byte[] {7, 8, 9})));
    assertThrows(
        ProtocolException.class,
        () ->
            OutboundN2nCaptureTransport.verifiedSinglePointFetch(
                N2nResponderSession.Point.at(1700, HASH), List.of(BLOCK, BLOCK)));
  }
}
