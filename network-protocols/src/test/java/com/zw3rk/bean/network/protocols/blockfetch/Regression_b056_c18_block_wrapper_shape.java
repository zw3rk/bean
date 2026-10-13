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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The era wrapper of a fetched block is {@code [era, block]} and nothing follows it. The consensus
 * HFC {@code decodeNS} reads it with {@code decodeListLenOf 2} and the whole message is decoded
 * with {@code decodeFull}, so a wrapper of another length, or bytes after the block, are refused.
 * That wrapper is ouroboros-consensus, which neither ledger tree holds; the block inside is {@code
 * decodeRecordNamed "Block" (const 5)} (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/BlockBody.hs:47-55}), identical in the relays tree.
 * {@link BlockView#decode} discarded the wrapper's count and never checked the end of input.
 */
final class Regression_b056_c18_block_wrapper_shape {

  private static BlockView real() throws Exception {
    try (InputStream in =
        Regression_b056_c18_block_wrapper_shape.class.getResourceAsStream(
            "/leios/blk-17246-conway.cbor")) {
      return BlockView.decode(BlockView.unwrapFetchedBlock(in.readAllBytes()));
    }
  }

  /** The canonical block record bytes, rebuilt from the view's parts. */
  private static byte[] record(BlockView v) {
    CborWriter w = new CborWriter().writeArrayHeader(1 + v.bodySegments().size());
    w.writeEncoded(v.headerCbor());
    v.bodySegments().forEach(w::writeEncoded);
    return w.toByteArray();
  }

  private static byte[] wrap(BlockView v, int pairLen, byte[] trailing) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes(
        new CborWriter().writeArrayHeader(pairLen).writeUInt(v.eraIndex()).toByteArray());
    out.writeBytes(record(v));
    for (int i = 2; i < pairLen; i++) {
      out.write(0xf6);
    }
    out.writeBytes(trailing);
    return out.toByteArray();
  }

  @Test
  @DisplayName("- a three-element era wrapper around a normal block is refused")
  void longerWrapperIsRefused() throws Exception {
    BlockView v = real();
    assertThrows(CborException.class, () -> BlockView.decode(wrap(v, 3, new byte[0])));
  }

  @Test
  @DisplayName("- a one-element era wrapper is refused")
  void shorterWrapperIsRefused() throws Exception {
    BlockView v = real();
    assertThrows(RuntimeException.class, () -> BlockView.decode(wrap(v, 1, new byte[0])));
  }

  @Test
  @DisplayName("- bytes after the block are refused")
  void trailingBytesAreRefused() throws Exception {
    BlockView v = real();
    assertThrows(CborException.class, () -> BlockView.decode(wrap(v, 2, new byte[] {0x00})));
  }

  @Test
  @DisplayName("+ the canonical two-element wrapper with nothing after it decodes unchanged")
  void canonicalIsUnchanged() throws Exception {
    BlockView v = real();
    BlockView again = BlockView.decode(wrap(v, 2, new byte[0]));
    assertArrayEquals(v.computedBodyHash(), again.computedBodyHash());
  }
}
