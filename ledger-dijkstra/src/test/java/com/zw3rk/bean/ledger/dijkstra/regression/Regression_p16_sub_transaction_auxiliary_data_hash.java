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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.auxiliaryDataHash;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.filled;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.signed;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * P16: a sub-transaction's auxiliary data is bound to the {@code auxiliary_data_hash} (key 7) of
 * its own body, as the parent's is to the parent's.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: SUBUTXOW runs {@code Shelley.validateMetadata pp
 * stAnnTx} on every sub-transaction ({@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxow.hs:254-255}), which fails a hash
 * without data ({@code MissingTxMetadata}), data without a hash ({@code MissingTxBodyMetadataHash})
 * and a hash that is not the data's ({@code ConflictingMetadataHash}); {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:438-454}. The relays' {@code
 * cardano-ledger-conway-1.22.1.0} has no such rule for a sub-transaction: its SUBUTXOW hands the
 * transaction to SUBUTXO ({@code Dijkstra/Rules/SubUtxow.hs:181-183}), which returns the state
 * untouched ({@code Dijkstra/Rules/SubUtxo.hs:168-170}).
 *
 * <p>bean bound the parent's auxiliary data and never read a sub-transaction's.
 */
final class Regression_p16_sub_transaction_auxiliary_data_hash {

  /** {@code {0: 1}}: a metadata map. */
  private static final byte[] AUXILIARY_DATA = HexFormat.of().parseHex("a10001");

  private static void validate(byte[] subTransaction) {
    byte[] tx = signed(parentBody(subTransactions(subTransaction)));
    HierarchyWire.validator(HierarchyWire.utxo()).validate(DijkstraTx.decodeTransaction(tx));
  }

  private static <T> void assertRefusedAs(Class<T> failure, byte[] subTransaction) {
    ValidationException refused =
        assertThrows(ValidationException.class, () -> validate(subTransaction));
    assertInstanceOf(failure, refused.structuredError().orElse(null), refused.getMessage());
  }

  // ---- the defect -------------------------------------------------------------------------------

  /** (−) Auxiliary data the body declares no hash for. */
  @Test
  void auxiliaryDataWithoutADeclaredHashIsRefused() {
    assertRefusedAs(ConwayApplyTxErr.MissingMetadataHash.class, signed(subBody(), AUXILIARY_DATA));
  }

  /** (−) A declared hash and no auxiliary data. */
  @Test
  void aDeclaredHashWithoutAuxiliaryDataIsRefused() {
    assertRefusedAs(
        ConwayApplyTxErr.MissingMetadata.class,
        signed(subBody(auxiliaryDataHash(Blake2b.hash256(AUXILIARY_DATA)))));
  }

  /** (−) A declared hash that is not the hash of the auxiliary data. */
  @Test
  void aDeclaredHashOfOtherDataIsRefused() {
    assertRefusedAs(
        ConwayApplyTxErr.ConflictingMetadataHash.class,
        signed(subBody(auxiliaryDataHash(filled(32, 0x77))), AUXILIARY_DATA));
  }

  // ---- the valid neighbours ---------------------------------------------------------------------

  /** (+) The declared hash is the hash of the auxiliary data. */
  @Test
  void auxiliaryDataWithItsDeclaredHashIsAccepted() {
    assertDoesNotThrow(
        () ->
            validate(
                signed(
                    subBody(auxiliaryDataHash(Blake2b.hash256(AUXILIARY_DATA))), AUXILIARY_DATA)));
  }

  /** (+) Neither a hash nor auxiliary data. */
  @Test
  void noHashAndNoAuxiliaryDataIsAccepted() {
    assertDoesNotThrow(() -> validate(signed(subBody())));
  }
}
