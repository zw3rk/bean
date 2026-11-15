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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (D-AUX): the {@code auxiliary_data_hash} binding existed <b>only in the mempool</b>.
 * {@code ConwayTx.auxDataHash} / {@code ConwayTx.requireValidMetadata} had exactly two production
 * callers, both in {@code Mempool}; no block path consumed {@code BlockTransaction.auxBytes}. So a
 * block whose transaction declares {@code auxiliary_data_hash = H} while carrying auxiliary data
 * that hashes to {@code H'} was rejected by cardano-node and <b>applied</b> by bean — bean then
 * follows a chain the network abandons.
 *
 * <h2>What the Haskell ledger does (not what the CDDL says)</h2>
 *
 * The rule is UTXOW's {@code validateMetadata}, {@code
 * cardano-ledger@a8202cd7f3:eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:436-454}:
 *
 * <pre>{@code
 * validateMetadata pp stAnnTx =
 *   case (txBody ^. auxDataHashTxBodyL, tx ^. auxDataTxL) of
 *     (SNothing, SNothing) -> pure ()
 *     (SJust mdh, SNothing) -> failure $ MissingTxMetadata mdh
 *     (SNothing, SJust md') -> failure $ MissingTxBodyMetadataHash (hashTxAuxData md')
 *     (SJust mdh, SJust md') -> sequenceA_
 *       [ failureUnless (hashTxAuxData md' == mdh) $ ConflictingMetadataHash ...
 *       , failureUnless (validateTxAuxData (stAnnTx ^. cacheStAnnTxG) pv md') InvalidMetadata ]
 * }</pre>
 *
 * It is reached from <em>every</em> era's UTXOW — {@code Alonzo/Rules/Utxow.hs:376}, {@code
 * Babbage/Rules/Utxow.hs:389}, {@code Dijkstra/Rules/Utxow.hs:297} all run {@code runTestOnSignal $
 * Shelley.validateMetadata pp stAnnTx} — and UTXOW sits <b>above</b> UTXOS, where the {@code
 * is_valid} split happens, so it binds on the phase-2-invalid branch too. That is why the check
 * below is placed before the split and is asserted on a chain-invalid transaction.
 *
 * <h2>The 64-byte metadatum rule is NOT unconditional — and that half is version-gated here</h2>
 *
 * The {@code text/bytes .size (0..64)} bound is enforced in the <em>decoder</em>, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs:154-184}, and it is gated:
 *
 * <pre>{@code decodeMetadatum = do { dv <- getDecoderVersion; let checkSizes = dv > natVersion @2 }}</pre>
 *
 * so at protocol major 2 — the Shelley era — an over-64-byte metadatum leaf is <b>legal on chain</b>
 * and cardano-node accepts it. Enforcing it unconditionally would false-reject real Shelley-era
 * mainnet history on a from-genesis fold: precisely the #156 class. The hash binding itself carries
 * no such gate, so only the size half is conditioned on {@code protocolMajor > 2}.
 */
final class Regression_d_aux_block_path_auxiliary_data_hash {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] SPEND_INPUT_ID = filled(32, 0x01);
  private static final byte[] COLLATERAL_INPUT_ID = filled(32, 0x02);

  /** Shelley-form auxiliary data: the bare metadata map {@code {1: h'ff'}}. */
  private static byte[] auxData() {
    return new CborWriter().writeMapHeader(1).writeUInt(1).writeBytes(new byte[] {(byte) 0xff})
        .toByteArray();
  }

  /**
   * Alonzo-form auxiliary data {@code #6.259({0: {1: <text>}})} whose single metadatum leaf is
   * {@code len} bytes of {@code 'a'} — over 64 it violates {@code text .size (0..64)}.
   */
  private static byte[] auxDataWithTextLeaf(int len) {
    return new CborWriter()
        .writeTag(259)
        .writeMapHeader(1)
        .writeUInt(0)
        .writeMapHeader(1)
        .writeUInt(1)
        .writeText("a".repeat(len))
        .toByteArray();
  }

  /**
   * A real-shaped Conway {@code transaction_body}: spend input, one 29-byte-address output, fee,
   * an optional {@code auxiliary_data_hash} (key 7) and a collateral input (key 13) so the
   * chain-invalid apply path has collateral to resolve.
   */
  private static byte[] body(byte[] declaredAuxHash) {
    CborWriter w = new CborWriter().writeMapHeader(declaredAuxHash == null ? 4 : 5);
    w.writeUInt(0) // inputs
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(SPEND_INPUT_ID)
        .writeUInt(0);
    w.writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
        .writeUInt(900_000);
    w.writeUInt(2).writeUInt(100_000); // fee
    if (declaredAuxHash != null) {
      w.writeUInt(7).writeBytes(declaredAuxHash); // auxiliary_data_hash
    }
    w.writeUInt(13) // collateral inputs
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL_INPUT_ID)
        .writeUInt(0);
    return w.toByteArray();
  }

  /**
   * The four segregated Conway body segments carrying exactly one chain-invalid transaction, with
   * {@code aux} in the {@code auxiliary_data_set} when non-null.
   */
  private static ConwayBlockBody.BlockTransaction blockTx(byte[] declaredAuxHash, byte[] aux) {
    byte[] bodyBytes = body(declaredAuxHash);
    byte[] witnessBytes = new CborWriter().writeMapHeader(0).toByteArray();
    CborWriter auxSet = new CborWriter().writeMapHeader(aux == null ? 0 : 1);
    if (aux != null) {
      auxSet.writeUInt(0).writeEncoded(aux);
    }
    List<byte[]> segments =
        List.of(
            new CborWriter().writeArrayHeader(1).writeEncoded(bodyBytes).toByteArray(),
            new CborWriter().writeArrayHeader(1).writeEncoded(witnessBytes).toByteArray(),
            auxSet.toByteArray(),
            new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray()); // tx 0 is invalid
    ConwayBlockBody decoded = ConwayBlockBody.decode(segments);
    assertEquals(1, decoded.transactions().size());
    ConwayBlockBody.BlockTransaction bt = decoded.transactions().get(0);
    // The decode must be byte-exact in both raw components the new rule reads.
    assertArrayEquals(bodyBytes, bt.bodyBytes(), "body bytes must survive the decode verbatim");
    assertArrayEquals(aux, bt.auxBytes(), "aux bytes must survive the decode verbatim");
    return bt;
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(new Transaction.Input(SPEND_INPUT_ID, 0), UtxoEntry.ofCoin(1_000_000));
    utxo.put(new Transaction.Input(COLLATERAL_INPUT_ID, 0), UtxoEntry.ofCoin(5_000_000));
    return new LedgerValidator(utxo);
  }

  // ───────────────────────────── (−) the three UTXOW failures ─────────────────────────────

  /** {@code ConflictingMetadataHash}: the declared hash is not the hash of the carried data. */
  @Test
  void conflictingAuxiliaryDataHashIsRejectedOnTheBlockPath() {
    byte[] aux = auxData();
    ConwayBlockBody.BlockTransaction bt = blockTx(filled(32, 0x7e), aux);
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> validator().applyBlockTransaction(bt));
    assertEquals(
        true,
        rejected.getMessage().contains("auxiliary_data_hash"),
        "the block path must name the auxiliary-data binding: " + rejected.getMessage());
  }

  /** {@code MissingTxBodyMetadataHash}: auxiliary data present, body declares no hash. */
  @Test
  void auxiliaryDataWithNoDeclaredHashIsRejectedOnTheBlockPath() {
    ConwayBlockBody.BlockTransaction bt = blockTx(null, auxData());
    assertThrows(ValidationException.class, () -> validator().applyBlockTransaction(bt));
  }

  /** {@code MissingTxMetadata}: the body declares a hash but the block carries no auxiliary data. */
  @Test
  void aDeclaredHashWithNoAuxiliaryDataIsRejectedOnTheBlockPath() {
    ConwayBlockBody.BlockTransaction bt = blockTx(filled(32, 0x7e), null);
    assertThrows(ValidationException.class, () -> validator().applyBlockTransaction(bt));
  }

  /** {@code InvalidMetadata}: a 65-byte text leaf breaks {@code text .size (0..64)} from PV 3 on. */
  @Test
  void anOversizeMetadatumLeafIsRejectedOnTheBlockPath() {
    byte[] aux = auxDataWithTextLeaf(65);
    ConwayBlockBody.BlockTransaction bt = blockTx(Blake2b.hash256(aux), aux);
    assertThrows(ValidationException.class, () -> validator().applyBlockTransaction(bt));
  }

  // ───────────────── (+) what the ledger accepts must keep being accepted ─────────────────

  /** The canonical binding — declared hash == Blake2b-256 of the carried auxiliary data. */
  @Test
  void theCanonicalAuxiliaryDataBindingStillApplies() {
    byte[] aux = auxData();
    ConwayBlockBody.BlockTransaction bt = blockTx(Blake2b.hash256(aux), aux);
    assertDoesNotThrow(() -> validator().applyBlockTransaction(bt));
  }

  /** A transaction with neither a declared hash nor auxiliary data — the overwhelming majority. */
  @Test
  void aTransactionWithNoAuxiliaryDataAtAllStillApplies() {
    ConwayBlockBody.BlockTransaction bt = blockTx(null, null);
    assertDoesNotThrow(() -> validator().applyBlockTransaction(bt));
  }

  /** A 64-byte leaf is exactly at the bound and legal at every protocol version. */
  @Test
  void aSixtyFourByteMetadatumLeafIsStillAccepted() {
    byte[] aux = auxDataWithTextLeaf(64);
    ConwayBlockBody.BlockTransaction bt = blockTx(Blake2b.hash256(aux), aux);
    assertDoesNotThrow(() -> validator().applyBlockTransaction(bt));
  }

  /**
   * The leniency half. {@code decodeMetadatum}'s {@code checkSizes = dv > natVersion @2} means the
   * 64-byte bound does <b>not</b> bind at protocol major 2, so a Shelley-era block carrying a
   * larger leaf is canonical history and must keep folding. Only the size half is gated — the hash
   * binding above still holds here, which is why this transaction declares the true hash.
   */
  @Test
  void atProtocolMajorTwoTheSixtyFourByteRuleDoesNotBind() {
    byte[] aux = auxDataWithTextLeaf(65);
    ConwayBlockBody.BlockTransaction bt = blockTx(Blake2b.hash256(aux), aux);
    LedgerValidator shelley = validator();
    shelley.setProtocolMajor(2);
    assertDoesNotThrow(
        () -> shelley.applyBlockTransaction(bt),
        "PV2 predates the metadatum size rule — rejecting it would false-reject Shelley history");
  }
}
