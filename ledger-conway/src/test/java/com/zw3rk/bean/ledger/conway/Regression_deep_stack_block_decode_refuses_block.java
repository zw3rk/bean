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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.MIN_BODY;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

/**
 * DEEP-STACK: a block body's decode is a pure function of its bytes, so a {@link
 * StackOverflowError} inside it is that block's. The three block decoders ({@code decode} of a
 * segregated body, {@code decodeNonSegregated}, {@code decodeBlockTransaction} for an Endorser
 * Block closure entry) now refuse the block as undecodable ({@link CborException}), which every
 * caller already handles by refusing the block, instead of letting the Error reach fork selection
 * or the adoption sink, which halt the node for any Error. Another Error is still not caught.
 *
 * <p>The overflow is injected through the Dijkstra era judge, which a PV 12 decode consults for
 * every transaction: after the CBOR-DEPTH fixes no block within the body-size limit overflows.
 */
final class Regression_deep_stack_block_decode_refuses_block {

  /** A Dijkstra era judge whose per-transaction query throws what {@code thrown} supplies. */
  private static TxLevelProjection throwing(Supplier<Error> thrown) {
    return new TxLevelProjection() {
      @Override
      public boolean isHierarchy(byte[] rawBody) {
        return false;
      }

      @Override
      public List<TxLevel> levelsOf(byte[] rawBody) {
        throw new UnsupportedOperationException();
      }

      @Override
      public boolean claimsRawParts(byte[] rawBody, byte[] rawWitnessSet) {
        throw thrown.get();
      }
    };
  }

  private static final List<byte[]> SEGMENTS =
      List.of(cat(hex("81"), MIN_BODY), hex("81a0"), hex("a0"), hex("80"));

  /** A one-transaction prototype-2026w35 non-segregated Dijkstra body. */
  private static final byte[] NON_SEGREGATED =
      new CborWriter()
          .writeArrayHeader(4)
          .writeNull()
          .writeArrayHeader(1)
          .writeArrayHeader(3)
          .writeEncoded(MIN_BODY)
          .writeEncoded(hex("a0"))
          .writeNull()
          .writeNull()
          .writeNull()
          .toByteArray();

  /** {@code [body, witnesses, nil, true]}: one Endorser Block closure entry. */
  private static final byte[] BLOCK_TRANSACTION = cat(hex("84"), MIN_BODY, hex("a0f6f5"));

  private static List<Executable> decoders(TxLevelProjection judge) {
    return List.of(
        () -> ConwayBlockBody.decode(SEGMENTS, false, 12, judge),
        () -> ConwayBlockBody.decodeNonSegregated(NON_SEGREGATED, 12, judge, true),
        () -> ConwayBlockBody.decodeBlockTransaction(BLOCK_TRANSACTION, judge));
  }

  /** (+) The inputs decode when nothing overflows. */
  @Test
  void theBlocksDecodeUnderTheInertJudge() throws Throwable {
    for (Executable decode : decoders(TxLevelProjection.CONWAY)) {
      decode.execute();
    }
  }

  /** (-) An overflow inside each block decoder is an undecodable block, counted. */
  @Test
  void anOverflowInsideTheDecodeRefusesTheBlock() {
    long before = ConwayBlockBody.decodeStackOverflows();
    for (Executable decode : decoders(throwing(StackOverflowError::new))) {
      CborException refused = assertThrows(CborException.class, decode);
      assertTrue(refused.getMessage().contains("StackOverflowError"), refused.getMessage());
      assertTrue(refused.getCause() instanceof StackOverflowError);
    }
    assertEquals(before + 3, ConwayBlockBody.decodeStackOverflows());
  }

  /** (+) Any other Error is still not the decoder's to handle. */
  @Test
  void otherErrorsStillEscape() {
    for (Executable decode : decoders(throwing(() -> new OutOfMemoryError("injected")))) {
      assertThrows(OutOfMemoryError.class, decode);
    }
  }
}
