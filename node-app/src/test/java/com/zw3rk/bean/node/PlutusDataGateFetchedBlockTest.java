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
 * A fetched Conway block whose transaction holds a Plutus {@code Data} value the ledger decoder
 * cannot read, or an inline datum without the {@code #6.24} wrapper, is refused by the follow
 * path's decode, as {@code decodeShelleyBlock} refuses it (cardano-ledger {@code a8202cd7f3} {@code
 * Plutus/Data.hs:99-103, :220-239}). The body hash is correct: the sender chose the header, so the
 * hash proves nothing about the datum. The valid twin passes. Hand-built; mirrors {@code
 * conway:datum_option/invalid-zap-1/00073-baefd23a28650a01} and {@code
 * conway:plutus_data/invalid-zap-1/00001-b8605f98285c1057}. The closure-entry collector of the
 * mempool prune sink reads the same standalone transaction and declines the entry.
 */
final class PlutusDataGateFetchedBlockTest {

  private static byte[] bytes(int length) {
    return new CborWriter().writeBytes(filled(length, 0x11)).toByteArray();
  }

  /** The transaction body: one input, one output carrying {@code inlineDatumOption}. */
  private static byte[] body(byte[] inlineDatumOption) {
    CborWriter w = new CborWriter().writeMapHeader(3);
    w.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x20))
        .writeUInt(0);
    w.writeUInt(1).writeArrayHeader(1).writeMapHeader(3);
    w.writeUInt(0).writeBytes(filled(29, 0x61)).writeUInt(1).writeUInt(1);
    w.writeUInt(2).writeEncoded(inlineDatumOption);
    w.writeUInt(2).writeUInt(1);
    return w.toByteArray();
  }

  /** {@code [1, #6.24(bytes)]}. */
  private static byte[] inline(byte[] data) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeTag(24)
        .writeBytes(data)
        .toByteArray();
  }

  private static List<byte[]> segments(byte[] txBody, byte[] witnessSet) {
    return List.of(
        concat(new byte[] {(byte) 0x81}, txBody),
        concat(new byte[] {(byte) 0x81}, witnessSet),
        new byte[] {(byte) 0xa0},
        new byte[] {(byte) 0x80});
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] r = new byte[a.length + b.length];
    System.arraycopy(a, 0, r, 0, a.length);
    System.arraycopy(b, 0, r, a.length, b.length);
    return r;
  }

  private static void validate(List<byte[]> segs, boolean expectRefusal) {
    int size = segs.stream().mapToInt(s -> s.length).sum();
    byte[] header = conwayHeader(42, size, bodyHashOf(segs));
    byte[] raw = conwayBlock(header, segs);
    byte[] hash = Blake2b.hash256(header);
    if (expectRefusal) {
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

  @Test
  void aFetchedBlockWithANotDataInlineDatumIsRefusedAndItsValidTwinIsNot() {
    byte[] emptyWitnessSet = new byte[] {(byte) 0xa0};
    validate(segments(body(inline(bytes(64))), emptyWitnessSet), false);
    validate(segments(body(inline(bytes(65))), emptyWitnessSet), true);
    // No #6.24 wrapper: [1, h'01'].
    validate(segments(body(new byte[] {(byte) 0x82, 0x01, 0x41, 0x01}), emptyWitnessSet), true);
  }

  @Test
  void aFetchedBlockWithANotDataWitnessDatumOrRedeemerIsRefused() {
    byte[] plainBody = body(inline(bytes(64)));
    byte[] witnessDatum = concat(new byte[] {(byte) 0xa1, 0x04, (byte) 0x81}, bytes(65));
    byte[] redeemer =
        concat(
            concat(
                new byte[] {(byte) 0xa1, 0x05, (byte) 0xa1, (byte) 0x82, 0x00, 0x00, (byte) 0x82},
                bytes(65)),
            new byte[] {(byte) 0x82, 0x00, 0x00});
    validate(segments(plainBody, witnessDatum), true);
    validate(segments(plainBody, redeemer), true);
    byte[] validDatum = concat(new byte[] {(byte) 0xa1, 0x04, (byte) 0x81}, bytes(64));
    validate(segments(plainBody, validDatum), false);
  }

  /** The prune sink's closure-entry collector: a refused entry makes it decline, not fold. */
  @Test
  void theClosureEntryCollectorDeclinesANotDataEntry() {
    for (boolean valid : new boolean[] {true, false}) {
      byte[] entry =
          concat(
              concat(new byte[] {(byte) 0x84}, body(inline(bytes(valid ? 64 : 65)))),
              new byte[] {(byte) 0xa0, (byte) 0xf5, (byte) 0xf6});
      if (valid) {
        assertEquals(1, MempoolPruneBlockSink.closureEntryInputs(entry).size());
      } else {
        assertThrows(CborException.class, () -> MempoolPruneBlockSink.closureEntryInputs(entry));
      }
    }
  }
}
