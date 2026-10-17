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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Regression test for Z-GENTXERA: {@link GenTx#extractStandaloneTx} must reject unsupported
 * HardFork {@code GenTx} era indices (only Conway {@code 6} and Dijkstra {@code 7} are valid
 * submission eras; cf. {@code ouroboros-consensus} {@code
 * HardFork/Combinator/Serialisation/Common.hs:decodeNS} and {@code
 * HardFork/Combinator/Mempool.hs:61-66, 450-457}) and must reject trailing bytes after the
 * 2-element {@code [eraIndex, innerTx]} envelope ({@code decodeFull'}).
 */
final class Regression_z_gentxera_envelope_validation {

  private static final byte[] TX4 = {
    (byte) 0x84, (byte) 0xa0, (byte) 0xa0, (byte) 0xf5, (byte) 0xf6
  };
  private static final byte[] TX3 = {(byte) 0x83, (byte) 0xa0, (byte) 0xa0, (byte) 0xf6};

  @AfterEach
  void restore() {
    Era.enableDijkstra(true);
  }

  private static byte[] wrappedCborInCbor(long era, byte[] innerTx) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(era)
        .writeCborInCbor(innerTx)
        .toByteArray();
  }

  private static byte[] wrappedBare(long era, byte[] innerTx) {
    return new CborWriter().writeArrayHeader(2).writeUInt(era).writeEncoded(innerTx).toByteArray();
  }

  private static byte[] withTrailingByte(byte[] envelope, byte trailing) {
    byte[] out = Arrays.copyOf(envelope, envelope.length + 1);
    out[envelope.length] = trailing;
    return out;
  }

  @Test
  void rejectsUnsupportedEraIndexInGenTxEnvelope() {
    long[] invalidEras = {
      0L, // Byron
      1L, // Shelley
      2L, // Allegra
      3L, // Mary
      4L, // Alonzo
      5L, // Babbage
      8L, // past Dijkstra
      99L,
      0x8000_0000_0000_0006L, // uint64 >= 2^63 with low bits == 6
      0xffff_ffff_ffff_ffffL // 2^64 - 1
    };
    for (long era : invalidEras) {
      assertThrows(
          CborException.class,
          () -> GenTx.extractStandaloneTx(wrappedCborInCbor(era, TX4)),
          "must reject tag-24 GenTx with unsupported era index " + Long.toUnsignedString(era));
      assertThrows(
          CborException.class,
          () -> GenTx.extractStandaloneTx(wrappedBare(era, TX4)),
          "must reject bare GenTx with unsupported era index " + Long.toUnsignedString(era));
    }
  }

  @Test
  void rejectsTrailingBytesAfterGenTxEnvelope() {
    Era.enableDijkstra(true);
    byte[] validConwayTag24 = GenTx.wrapConwayInCbor(TX4);
    byte[] validConwayBare = GenTx.wrapConway(TX4);
    byte[] validDijkstraTag24 = GenTx.wrapInCbor(GenTx.DIJKSTRA_ERA_INDEX, TX3);

    assertThrows(
        CborException.class,
        () -> GenTx.extractStandaloneTx(withTrailingByte(validConwayTag24, (byte) 0x00)));
    assertThrows(
        CborException.class,
        () -> GenTx.extractStandaloneTx(withTrailingByte(validConwayBare, (byte) 0xf6)));
    assertThrows(
        CborException.class,
        () -> GenTx.extractStandaloneTx(withTrailingByte(validDijkstraTag24, (byte) 0x00)));
  }

  @Test
  void acceptsValidConwayAndDijkstraEnvelopesAndBareStandaloneTransactions() {
    Era.enableDijkstra(true);
    assertArrayEquals(TX4, GenTx.extractStandaloneTx(GenTx.wrapConwayInCbor(TX4)));
    assertArrayEquals(TX4, GenTx.extractStandaloneTx(GenTx.wrapConway(TX4)));
    assertArrayEquals(
        TX3, GenTx.extractStandaloneTx(GenTx.wrapInCbor(GenTx.DIJKSTRA_ERA_INDEX, TX3)));
    assertArrayEquals(TX4, GenTx.extractStandaloneTx(TX4));
    assertArrayEquals(TX3, GenTx.extractStandaloneTx(TX3));
  }
}
