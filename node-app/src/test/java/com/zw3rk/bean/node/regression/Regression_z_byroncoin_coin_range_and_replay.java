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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Z-BYRONCOIN, Z-ERAALIAS, Z-DECODENPE:
 *
 * <ol>
 *   <li><b>Z-BYRONCOIN:</b> {@code Cardano.Chain.Common.Lovelace.mkLovelace} ({@code
 *       eras/byron/ledger/impl/src/Cardano/Chain/Common/Lovelace.hs:107-112, 179-187}, invoked by
 *       {@code DecCBOR TxOut} at {@code Cardano/Chain/UTxO/Tx.hs:216-220}) bounds every Byron
 *       {@code TxOut} coin to {@code [0, maxLovelaceVal]} where {@code maxLovelaceVal =
 *       45_000_000_000_000_000L}. Both {@link ByronTx#decodeBlockTxs} and {@link MultiEraReplay}
 *       must reject out-of-range coins.
 *   <li><b>Z-ERAALIAS:</b> {@link MultiEraReplay} must validate the 64-bit HFC era arm {@code
 *       rawArm} in {@code [0, 8]} before narrowing to {@code int}, so high-32-bit values such as
 *       {@code (1L << 32) | 7} do not alias to valid era arms.
 *   <li><b>Z-DECODENPE:</b> {@link MultiEraReplay} must reject truncated Shelley+ block inner
 *       arrays ({@code n < 4}) with {@link CborException} instead of passing {@code null} {@code
 *       bodies} or {@code witnessSets} to {@code ConwayTx} and throwing {@link
 *       NullPointerException}.
 * </ol>
 */
final class Regression_z_byroncoin_coin_range_and_replay {

  /**
   * A CRC-valid Byron address (zero root, no attributes, type 0): the decode refuses a malformed
   * output address by default (cardano.bean.byron.address.enforce).
   */
  private static final byte[] STAND_IN_ADDRESS =
      com.zw3rk.bean.ledger.byron.ByronAddress.encode(
          new byte[28], new CborWriter().writeMapHeader(0).toByteArray(), 0);

  private static final long MAX_LOVELACE = 45_000_000_000_000_000L;

  @Test
  void byronTxDecodeRejectsCoinAboveMaxLovelaceAndUnsigned64BitNegative() {
    byte[] spentTxId = filled(32, 0xB0);
    for (long invalidCoin : new long[] {MAX_LOVELACE + 1, Long.MAX_VALUE, Long.MIN_VALUE, -1L}) {
      byte[] block = byronBlock(byronTx(spentTxId, invalidCoin));
      assertThrows(
          CborException.class,
          () -> ByronTx.decodeBlockTxs(block),
          "ByronTx.decodeBlockTxs must reject coin=" + Long.toUnsignedString(invalidCoin));
    }
  }

  @Test
  void multiEraReplayRejectsByronOutputAboveMaxLovelaceOrNegative() {
    byte[] spentTxId = filled(32, 0xB0);
    for (long invalidCoin : new long[] {MAX_LOVELACE + 1, Long.MAX_VALUE, Long.MIN_VALUE, -1L}) {
      MultiEraReplay replay = new MultiEraReplay(2_000_000L, 1 << 10);
      replay.seedOutput(spentTxId, 0, MAX_LOVELACE);
      byte[] block = byronBlock(byronTx(spentTxId, invalidCoin));
      assertThrows(
          IllegalArgumentException.class,
          () -> replay.applyBlocks(List.of(block)),
          "MultiEraReplay must reject Byron block with coin=" + Long.toUnsignedString(invalidCoin));
      assertEquals(0, replay.byronTxApplied());
      assertEquals(0, replay.conservationViolations());
    }
  }

  @Test
  void multiEraReplayRejectsHigh32BitAliasedEraArmsWithCborException() {
    for (long aliasedArm : new long[] {9L, (1L << 32), (1L << 32) | 1L, (1L << 32) | 7L, -1L}) {
      byte[] block =
          new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(aliasedArm)
              .writeArrayHeader(5)
              .writeArrayHeader(0) // header
              .writeArrayHeader(0) // bodies
              .writeArrayHeader(0) // witnessSets
              .writeMapHeader(0) // aux
              .writeArrayHeader(0) // invalid
              .toByteArray();
      MultiEraReplay replay = new MultiEraReplay(2_000_000L, 1 << 10);
      assertThrows(
          CborException.class,
          () -> replay.applyBlocks(List.of(block)),
          "Aliased HFC era arm "
              + Long.toUnsignedString(aliasedArm)
              + " must fail with CborException");
    }
  }

  @Test
  void multiEraReplayRejectsTruncatedShelleyPlusBlockWithCborExceptionNotNpe() {
    for (int innerArity : new int[] {0, 1, 2, 3}) {
      CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(7).writeArrayHeader(innerArity);
      for (int i = 0; i < innerArity; i++) {
        w.writeArrayHeader(0);
      }
      byte[] truncated = w.toByteArray();
      MultiEraReplay replay = new MultiEraReplay(2_000_000L, 1 << 10);
      assertThrows(
          CborException.class,
          () -> replay.applyBlocks(List.of(truncated)),
          "Truncated Conway block of arity " + innerArity + " must fail with CborException");
    }
  }

  @Test
  void byronTxAtMaxLovelaceAndZeroDecodesAndFoldsCleanly() {
    byte[] spent0 = filled(32, 0xB1);
    byte[] spent1 = filled(32, 0xB2);
    MultiEraReplay replay = new MultiEraReplay(2_000_000L, 1 << 10);
    replay.seedOutput(spent0, 0, MAX_LOVELACE);
    replay.seedOutput(spent1, 0, 1_000L);

    byte[] blockMax = byronBlock(byronTx(spent0, MAX_LOVELACE));
    byte[] blockZero = byronBlock(byronTx(spent1, 0L));

    List<ByronTx> decodedMax = ByronTx.decodeBlockTxs(blockMax);
    assertEquals(1, decodedMax.size());
    assertEquals(MAX_LOVELACE, decodedMax.get(0).outputs().get(0).coin());

    replay.applyBlocks(List.of(blockMax, blockZero));
    assertEquals(2, replay.byronTxApplied());
    assertEquals(0, replay.danglingInputs());
    assertEquals(2, replay.conservationChecked());
    assertEquals(0, replay.conservationViolations());
  }

  private static byte[] byronTx(byte[] spentTxId, long outputCoin) {
    byte[] outRef =
        new CborWriter().writeArrayHeader(2).writeBytes(spentTxId).writeUInt(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeCborInCbor(outRef)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeEncoded(STAND_IN_ADDRESS)
        .writeUInt(outputCoin)
        .writeMapHeader(0)
        .toByteArray();
  }

  private static byte[] byronBlock(byte[] tx) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeArrayHeader(4)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeEncoded(tx)
        .writeArrayHeader(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(1) // extra: [{}], the empty ExtraBodyData (HC49)
        .writeMapHeader(0)
        .toByteArray();
  }

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
