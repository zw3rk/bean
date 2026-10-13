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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/** H-06: the fetched-block raw-wire gate is explicit, default off, and preserves valid follow. */
final class Regression_adversarial_h06_strict_wire_follow {

  @Test
  void defaultOffStillRejectsMismatchedParallelVectors() {
    // D-BVEC: b == w is no longer a strict-wire option. ConwayBlockBody.decode runs
    // StrictBlockVectorCheck unconditionally, as cardano-node's body decoder does, so the gate's
    // default-off posture no longer admits one body with zero witness sets.
    assertFalse(
        StrictWireValidation.enforcementConfigured(),
        "the strict-wire enforce property must be absent/false in the shipped test posture");
    byte[] raw = conwayBlock(mismatchedVectors());
    BlockView view = BlockView.decode(raw);

    assertThrows(
        CborException.class,
        () ->
            NodeFollower.validateFetchedBlock(
                raw, view.headerHash(), Point.at(view.header().slot(), view.headerHash())));
  }

  @Test
  void enabledFollowGateRejectsMismatchedParallelVectors() {
    byte[] raw = conwayBlock(mismatchedVectors());
    BlockView view = BlockView.decode(raw);

    assertThrows(
        CborException.class,
        () ->
            NodeFollower.validateFetchedBlock(
                raw, view.headerHash(), Point.at(view.header().slot(), view.headerHash()), true));
  }

  @Test
  void enabledFollowGateKeepsAValidConwayBlockLive() {
    byte[] raw = conwayBlock(matchedVectors());
    BlockView view = BlockView.decode(raw);

    assertDoesNotThrow(
        () ->
            NodeFollower.validateFetchedBlock(
                raw, view.headerHash(), Point.at(view.header().slot(), view.headerHash()), true));
  }

  @Test
  void multiPeerFetchedBodyConstructionSiteEnforcesTheSameGate() {
    BlockView malformed = BlockView.decode(conwayBlock(mismatchedVectors()));
    BlockView valid = BlockView.decode(conwayBlock(matchedVectors()));

    assertThrows(
        CborException.class,
        () -> MultiPeerFollower.enforceStrictWireForFetchedBlock(malformed, true));
    assertDoesNotThrow(() -> MultiPeerFollower.enforceStrictWireForFetchedBlock(valid, true));
  }

  private static List<byte[]> mismatchedVectors() {
    return List.of(
        new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray(),
        new CborWriter().writeArrayHeader(0).toByteArray(),
        new CborWriter().writeMapHeader(0).toByteArray(),
        new CborWriter().writeArrayHeader(0).toByteArray());
  }

  private static List<byte[]> matchedVectors() {
    return List.of(
        // one transaction_body {0: [], 1: [], 2: 0}: a valid block's bodies decode
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray(),
        new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray(),
        new CborWriter().writeMapHeader(0).toByteArray(),
        new CborWriter().writeArrayHeader(0).toByteArray());
  }

  private static byte[] conwayBlock(List<byte[]> segments) {
    byte[] bodyHash = bodyHashOf(segments);
    byte[] header = conwayHeader(bodyHash);
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] segment : segments) {
      writer.writeEncoded(segment);
    }
    return writer.toByteArray();
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concatenated = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concatenated, i * 32, 32);
    }
    return Blake2b.hash256(concatenated);
  }

  private static byte[] conwayHeader(byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(42)
        .writeNull()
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

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
