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

import static com.zw3rk.bean.ledger.conway.IndefHex.h28;
import static com.zw3rk.bean.ledger.conway.IndefHex.h32;
import static com.zw3rk.bean.ledger.conway.IndefHex.hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, the block path. A block that carries a transaction whose records are spelled as
 * indefinite-length arrays is adopted by the node, so the transaction must decode: the block
 * decoder keeps a transaction it cannot decode as {@code decoded() == false} and the node then
 * leaves its inputs unspent and its outputs uncreated (a silent ledger-state divergence, with the
 * forge gate closed while the transaction is in the replayed chain). cardano-ledger decodes both
 * spellings at every decoder version; see {@link ConwayIndefiniteInputsTest} and {@link
 * ConwayIndefiniteWitnessesTest} for the rules. Mirrors the shape of the dataset's {@code
 * conway:transaction_input/valid/00004-9de5383c16eeb192} (hand-built bytes).
 */
class ConwayIndefiniteBlockPathTest {

  private static final String ADDR = "581d e0" + "11".repeat(28);
  private static final String VK = h32("aa");
  private static final String SIG = "5840" + "bb".repeat(64);

  private static ConwayBlockBody.BlockTransaction onlyTransaction(String body, String witnesses) {
    List<byte[]> segments =
        List.of(
            hex("81", body), // transaction_bodies
            hex("81", witnesses), // transaction_witness_sets
            hex("a0"), // auxiliary_data_set
            hex("80")); // invalid_transactions
    ConwayBlockBody block = ConwayBlockBody.decode(segments);
    assertEquals(1, block.transactions().size());
    return block.transactions().get(0);
  }

  @Test
  void aTransactionWithAnIndefiniteInputIsDecodedInsideABlock() {
    String body =
        IndefHex.body(0, "81 9f " + h32("ab") + " 00 ff", "81 a2 00 " + ADDR + " 01 01", "");
    ConwayBlockBody.BlockTransaction tx = onlyTransaction(body, "a0");
    assertTrue(tx.decoded(), "the transaction must decode, not be contained as undecodable");
    assertEquals(1, tx.tx().inputs().size());
    assertEquals(1, tx.tx().outputs().size());
  }

  @Test
  void aWitnessSetWithAnIndefiniteVkeyWitnessKeepsItsScriptInsideABlock() {
    String body = IndefHex.body(0, "81 82 " + h32("ab") + " 00", "81 a2 00 " + ADDR + " 01 01", "");
    String witnesses = "a2 00 81 9f " + VK + SIG + " ff 01 81 82 00 " + h28("11");
    ConwayBlockBody.BlockTransaction tx = onlyTransaction(body, witnesses);
    assertTrue(tx.decoded());
    assertEquals(1, tx.witnessSet().vkeyWitnesses().size());
    assertEquals(
        1, tx.witnessSet().nativeScripts().size(), "the script after the broken-off list is kept");
  }

  /**
   * The trailing-byte checks of the witness set and of the two fold re-readers are safe only if
   * {@code TxPartGrammar.normalize} hands them exactly one CBOR item, whatever indefinite records
   * the part holds.
   */
  @Test
  void normalizedPartsAreExactlyOneItem() {
    byte[] body =
        hex(
            IndefHex.body(
                1,
                "81 9f " + h32("ab") + " 00 ff",
                "81 a2 00 " + ADDR + " 01 9f 1a000f4240 a0 ff",
                "04 82 9f 00 82 00 " + h28("11") + " ff 82 00 82 00 " + h28("22")));
    byte[] ws = hex("a2 00 81 9f " + VK + SIG + " ff 05 a1 9f 00 00 ff 82 00 9f 01 02 ff");
    for (byte[] part :
        List.of(
            com.zw3rk.bean.cbor.TxPartGrammar.normalize(
                body, com.zw3rk.bean.cbor.TxPartGrammar.Part.BODY),
            com.zw3rk.bean.cbor.TxPartGrammar.normalize(
                ws, com.zw3rk.bean.cbor.TxPartGrammar.Part.WITNESS_SET))) {
      com.zw3rk.bean.cbor.CborReader r =
          new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(part));
      r.skipValue();
      assertTrue(!r.hasRemaining(), "one item, nothing after it");
    }
  }
}
