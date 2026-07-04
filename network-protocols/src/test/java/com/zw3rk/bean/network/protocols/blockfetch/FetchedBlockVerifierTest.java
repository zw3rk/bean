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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Regression coverage for FAD-01: fetched block bytes must bind to the ChainSync header. */
final class FetchedBlockVerifierTest {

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

  private static byte[] conwayHeader(long blockNo, long slot, byte[] prevHash, byte[] bodyHash) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(blockNo)
            .writeUInt(slot);
    if (prevHash.length == 0) {
      w.writeNull();
    } else {
      w.writeBytes(prevHash);
    }
    return w.writeBytes(filled(32, 0x11))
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

  private static BlockHeader inconsistent(BlockHeader h, int eraIndex, long blockNo, long slot) {
    return new BlockHeader(
        eraIndex,
        blockNo,
        slot,
        h.prevHash(),
        h.issuerVkeyHash(),
        h.vrfOutput(),
        h.bodySize(),
        h.bodyHash(),
        h.opcertCounter(),
        h.protocolMajor(),
        h.protocolMinor(),
        h.rawHeader());
  }

  @Test
  void acceptsMatchingConwayBlockAndReturnsBareBytes() {
    byte[] header = conwayHeader(17, 1700, filled(32, 0x01), bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    byte[] fetched = new CborWriter().writeCborInCbor(raw).toByteArray();
    BlockView view = BlockView.decode(raw);

    FetchedBlockVerifier.VerifiedBlock verified =
        FetchedBlockVerifier.verify(fetched, view.header(), Point.at(1700, view.headerHash()));

    assertArrayEquals(raw, verified.bareBlock(), "the BlockFetch tag-24 wrapper is stripped once");
    assertEquals(17, verified.view().header().blockNo());
  }

  @Test
  void rejectsBodyBytesThatDoNotMatchTheChainSyncHeaderCommitment() {
    byte[] header = conwayHeader(17, 1700, filled(32, 0x01), bodyHashOf(EMPTY_BODY));
    List<byte[]> tamperedBody =
        List.of(
            new byte[] {(byte) 0x81, (byte) 0xA0},
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0xA0},
            new byte[] {(byte) 0x80});
    byte[] raw = conwayBlock(header, tamperedBody);
    BlockView view = BlockView.decode(conwayBlock(header, EMPTY_BODY));

    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () ->
                FetchedBlockVerifier.verify(
                    raw, view.header(), Point.at(view.header().slot(), view.headerHash())));

    assertTrue(ex.getMessage().toLowerCase().contains("body hash"), ex.getMessage());
  }

  @Test
  void rejectsWhenDecodedBlockFieldsDoNotMatchTheChainSyncHeaderFields() {
    byte[] header = conwayHeader(17, 1700, filled(32, 0x01), bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    BlockHeader wrongSlot =
        inconsistent(
            view.header(),
            Era.CONWAY.telescopeIndex(),
            view.header().blockNo(),
            view.header().slot() + 1);

    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () ->
                FetchedBlockVerifier.verify(
                    raw, wrongSlot, Point.at(view.header().slot(), view.headerHash())));

    assertTrue(ex.getMessage().toLowerCase().contains("slot"), ex.getMessage());
  }

  @Test
  void rejectsWhenBlockEraDoesNotMatchTheChainSyncHeaderEra() {
    byte[] header = conwayHeader(17, 1700, filled(32, 0x01), bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    BlockHeader wrongEra =
        inconsistent(
            view.header(),
            Era.DIJKSTRA.telescopeIndex(),
            view.header().blockNo(),
            view.header().slot());

    ProtocolException ex =
        assertThrows(
            ProtocolException.class,
            () ->
                FetchedBlockVerifier.verify(
                    raw, wrongEra, Point.at(view.header().slot(), view.headerHash())));

    assertTrue(ex.getMessage().toLowerCase().contains("era"), ex.getMessage());
  }

  @Test
  void acceptsARealDijkstraRankingBlock() throws IOException {
    byte[] raw;
    try (InputStream in = getClass().getResourceAsStream("/leios/rb-81117-dijkstra.cbor")) {
      raw = in.readAllBytes();
    }
    BlockView view = BlockView.decode(raw);

    FetchedBlockVerifier.VerifiedBlock verified =
        FetchedBlockVerifier.verify(
            raw, view.header(), Point.at(view.header().slot(), view.headerHash()));

    assertTrue(verified.view().isDijkstra(), "Dijkstra ranking blocks are parsed and accepted");
    assertEquals(81117L, verified.view().header().blockNo());
  }
}
