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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.ADDRESS;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.FEE;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.PARENT_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_COIN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.SUB_IN;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.body;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.fee;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.input;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.inputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.keyHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.outputs;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.set;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.transaction;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.utxo;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.validator;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.witnessSet;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * LF4, rc-2026w41 step 7b: UTXOW's datum rule lets the top transaction of a non-legacy hierarchy
 * carry, as a supplemental datum, the datum of a sub-transaction's output or of an output a
 * sub-transaction's reference input names.
 *
 * <p>The rule, cardano-ledger {@code 505fa722}: {@code getSupplementalDataHashes =
 * getDijkstraSupplementalDataHashes} ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
 * UTxO.hs:201}), which for a top transaction unions {@code getBabbageSupplementalDataHashes} over
 * the top body and every sub-transaction body ({@code :213-230}); {@code missingRequiredDatums}
 * reads it ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Rules/Utxow.hs:236-245}) and fails
 * with {@code NotAllowedSupplementalDatums} for any other. In legacy mode UTXOW first drops the
 * sub-transactions ({@code Dijkstra/Rules/Utxow.hs:281-285}). At the Leios testnet's {@code
 * d93c6546} ({@code UTxO.hs:200}, {@code Rules/Utxow.hs:281}), the pin {@code a8202cd7f3} and the
 * relays' {@code cardano-ledger-conway-1.22.1.0} the allowed set is the top body's own, so W36
 * keeps refusing.
 *
 * <p>bean judges the datum rule in the script-purpose plan, which the hierarchy's validators run
 * under {@link ScriptPurposePlan#ENFORCE_UNRAISED_PROPERTY}; it is set for each test here.
 */
final class Regression_lf4_w41_parent_supplemental_datums_include_sub_transactions {

  /** The datum of the sub-transaction's output: the integer 42. */
  private static final byte[] OUTPUT_DATUM = {0x18, 0x2a};

  /** The datum of the output the sub-transaction's reference input names: the integer 43. */
  private static final byte[] REFERENCED_DATUM = {0x18, 0x2b};

  /** A datum no level names: the integer 44. */
  private static final byte[] STRAY_DATUM = {0x18, 0x2c};

  private static final byte[] REF_IN = filled(32, 0xC3);

  private String previous;

  @BeforeEach
  void enforceThePlan() {
    previous = System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, "true");
  }

  @AfterEach
  void restore() {
    if (previous == null) {
      System.clearProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY);
    } else {
      System.setProperty(ScriptPurposePlan.ENFORCE_UNRAISED_PROPERTY, previous);
    }
  }

  /** (−) W41: the parent may carry the datum of its sub-transaction's output. */
  @Test
  void w41AcceptsTheDatumOfASubTransactionsOutput() {
    assertDoesNotThrow(() -> judge(LeiosPrototype.W42, hierarchy(OUTPUT_DATUM)));
  }

  /** (−) W41: and the datum of an output its sub-transaction's reference input names. */
  @Test
  void w41AcceptsTheDatumOfASubTransactionsReferenceInput() {
    assertDoesNotThrow(() -> judge(LeiosPrototype.W42, hierarchy(REFERENCED_DATUM)));
  }

  /** (+) W41 still refuses a datum no level names. */
  @Test
  void w41StillRefusesAStrayDatum() {
    assertNotAllowed(LeiosPrototype.W42, hierarchy(STRAY_DATUM));
  }

  /** (+) Below W42 the allowed set is the parent's own, so both are refused. */
  @Test
  void belowW42StillRefusesASubTransactionsDatums() {
    assertNotAllowed(LeiosPrototype.NONE, hierarchy(OUTPUT_DATUM));
    assertNotAllowed(LeiosPrototype.NONE, hierarchy(REFERENCED_DATUM));
  }

  private static void assertNotAllowed(LeiosPrototype generation, byte[] tx) {
    ValidationException refused =
        assertThrows(ValidationException.class, () -> judge(generation, tx));
    assertInstanceOf(
        ConwayApplyTxErr.NotAllowedSupplementalDatums.class,
        refused.structuredError().orElse(null),
        refused.getMessage());
  }

  private static void judge(LeiosPrototype generation, byte[] tx) {
    Map<Transaction.Input, UtxoEntry> utxo = utxo();
    utxo.put(
        new Transaction.Input(REF_IN, 0),
        new UtxoEntry(
            1_000_000L,
            Credential.keyHash(keyHash()),
            null,
            MultiAsset.EMPTY,
            null,
            new Transaction.Output.OutputDatum(Blake2b.hash256(REFERENCED_DATUM), null)));
    validator(utxo).validate(DijkstraTx.decodeTransaction(tx, generation));
  }

  /**
   * A hierarchy whose one sub-transaction creates an output with the datum hash of {@link
   * #OUTPUT_DATUM} and reads {@link #REF_IN}, and whose parent carries {@code parentDatum} in its
   * witness set (key 4) and needs no script.
   */
  private static byte[] hierarchy(byte[] parentDatum) {
    byte[] sub =
        signed(
            body(
                inputs(SUB_IN),
                new Field(
                    1,
                    new CborWriter()
                        .writeArrayHeader(1)
                        .writeMapHeader(3)
                        .writeUInt(0)
                        .writeBytes(ADDRESS)
                        .writeUInt(1)
                        .writeUInt(SUB_COIN)
                        .writeUInt(2)
                        .writeArrayHeader(2)
                        .writeUInt(0)
                        .writeBytes(Blake2b.hash256(OUTPUT_DATUM))
                        .toByteArray()),
                new Field(18, set(input(REF_IN)))));
    byte[] parent =
        body(inputs(PARENT_IN), outputs(PARENT_COIN - FEE), fee(FEE), subTransactions(sub));
    byte[] datums = new CborWriter().writeArrayHeader(1).writeEncoded(parentDatum).toByteArray();
    return transaction(parent, witnessSet(parent, new Field(4, datums)), null);
  }
}
