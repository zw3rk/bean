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
package com.zw3rk.bean.ledger.byron.regression;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.byron.ByronTx;
import org.junit.jupiter.api.Test;

/**
 * ZD31: {@code ByronTx.decodeBlockTxs} read the transactions of a Byron block and discarded the
 * arity of the two records around them. Upstream sizes both: a block is {@code enforceSize
 * "Block" 3} and its body {@code enforceSize "Body" 4} (cardano-ledger {@code 9df9f98c}, {@code
 * Byron/Chain/Block/Block.hs} {@code decCBORABlock}; {@code Chain/Block/Body.hs:81-88}). A block
 * those decoders refuse folded its transactions into the replayed UTxO.
 *
 * <p>The payloads the UTxO does not need (ssc, delegation, update) are read as opaque items, so
 * their own grammar is not judged here.
 */
final class Regression_zd31_byron_block_envelope_and_body_arities {

  /** {@code [1, [header, body, extra]]} with the inner envelope and body of the given arities. */
  private static byte[] block(int envelopeArity, int bodyArity) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(1);
    w.writeArrayHeader(envelopeArity);
    w.writeArrayHeader(0); // header: a stand-in item
    w.writeArrayHeader(bodyArity);
    w.writeArrayHeader(0); // txPayload: no transactions
    for (int i = 1; i < bodyArity; i++) {
      w.writeArrayHeader(0); // ssc, dlg, upd (and any excess): stand-in items
    }
    for (int i = 2; i < envelopeArity; i++) {
      if (i == 2) {
        // HC49 residual: the extra is [{}], the empty ExtraBodyData (Block.hs decCBORABlock).
        w.writeArrayHeader(1).writeMapHeader(0);
      } else {
        w.writeArrayHeader(0); // any excess item
      }
    }
    return w.toByteArray();
  }

  /** (+) A block whose envelope has 3 elements and whose body has 4 decodes. */
  @Test
  void aWellSizedBlockDecodes() {
    assertTrue(ByronTx.decodeBlockTxs(block(3, 4)).isEmpty());
  }

  /** (−) The body is exactly four elements. */
  @Test
  void aBodyOfAnotherSizeIsRefused() {
    for (int arity : new int[] {1, 3, 5}) {
      assertThrows(
          CborException.class, () -> ByronTx.decodeBlockTxs(block(3, arity)), "body " + arity);
    }
  }

  /** (−) The envelope is exactly three elements. */
  @Test
  void anEnvelopeOfAnotherSizeIsRefused() {
    for (int arity : new int[] {2, 4}) {
      assertThrows(
          CborException.class, () -> ByronTx.decodeBlockTxs(block(arity, 4)), "envelope " + arity);
    }
  }
}
