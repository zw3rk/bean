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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A {@code total_collateral} (key 17) of 2^63 or more is a {@code Word64} the Haskell decoder
 * accepts, and a transaction the ledger rules can accept: bean must keep the value (raw 64 bits)
 * and read it unsigned, not refuse the body at decode time.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, Dijkstra at the Leios pin {@code d93c6546}):
 *
 * <ul>
 *   <li>{@code Coin}: {@code fromCBOR = Coin . toInteger <$> decodeWord64}
 *       (libs/cardano-ledger-core/.../Coin.hs:108-112); the body fields are plain {@code Coin}
 *       (Conway/TxBody.hs:235, :254) with no protocol-version gate.
 *   <li>key 17 has exactly one reader, {@code validateCollateralEqBalance}
 *       (Babbage/Rules/Utxo.hs:251, :310-315), reached from {@code validateTotalCollateral} only
 *       {@code unless (null redeemers)} (Babbage/Rules/Utxo.hs:210-211). A transaction without
 *       redeemers is valid with any total_collateral.
 * </ul>
 *
 * Mirrors the key-17 shape of {@code dijkstra:transaction_body/valid/00009-...}; only that key is
 * set so the body decodes under the fee, invalid_before and donation refusals that stay.
 */
final class Regression_cbd_uint64_total_collateral {

  private static final long TWO_POW_63 = Long.MIN_VALUE; // raw bits of 2^63
  private static final long UINT64_MAX = -1L; // raw bits of 2^64 - 1

  private static final byte[] SEED = filled(32, 0x42);
  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0x01), 0);
  private static final Transaction.Input COLLATERAL = new Transaction.Input(filled(32, 0x02), 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * {0: [SPENT], 1: [{0: addr, 1: 800000}], 2: 200000, 13: [COLLATERAL], key: value} with {@code
   * key} omitted when negative.
   */
  private static byte[] body(int key, long value, boolean withCollateralInput) {
    int entries = 3 + (withCollateralInput ? 1 : 0) + (key >= 0 ? 1 : 0);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(entries)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(SPENT.txId())
            .writeUInt(SPENT.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.uniform(0x61))
            .writeUInt(1)
            .writeUInt(800_000)
            .writeUInt(2)
            .writeUInt(200_000);
    if (withCollateralInput) {
      w.writeUInt(13)
          .writeTag(258)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(COLLATERAL.txId())
          .writeUInt(COLLATERAL.index());
    }
    if (key >= 0) {
      w.writeUInt(key).writeUInt(value);
    }
    return w.toByteArray();
  }

  private static byte[] body(int key, long value) {
    return body(key, value, false);
  }

  // ---- key 17: decode ---------------------------------------------------------------------------

  @Test
  void totalCollateralOfTwoPow63IsKeptAsRawBits() {
    Transaction tx = ConwayTx.decodeBody(body(17, TWO_POW_63));
    assertEquals(TWO_POW_63, tx.collateral().total(), "the raw 64 bits are kept");
    assertTrue(tx.collateral().totalPresent(), "an explicit SJust is present");
  }

  @Test
  void totalCollateralOfUint64MaxIsKeptAsRawBits() {
    Transaction tx = ConwayTx.decodeBody(body(17, UINT64_MAX));
    assertEquals(UINT64_MAX, tx.collateral().total());
    assertTrue(tx.collateral().totalPresent());
  }

  @Test
  void aBlockCarryingTotalCollateralOfTwoPow63IsDecodedNotContained() {
    ConwayBlockBody block = ConwayBlockBody.decode(segments(body(17, TWO_POW_63), true));
    ConwayBlockBody.BlockTransaction bt = block.transactions().get(0);
    assertTrue(bt.decoded(), "the transaction is applied, as every stock node applies it");
    assertEquals(1, bt.tx().inputs().size());
    assertEquals(1, bt.tx().outputs().size());
  }

  @Test
  void theWireTransactionWithTotalCollateralOfTwoPow63Decodes() {
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(body(17, TWO_POW_63))
            .writeMapHeader(0)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    assertDoesNotThrow(() -> ConwayTx.decodeTransaction(tx));
  }

  // ---- key 17: the collateral rule (redeemers only) ---------------------------------------------

  @Test
  void aTransactionWithoutRedeemersIsValidWhateverItsTotalCollateral() {
    Transaction tx = ConwayTx.decodeBody(body(17, TWO_POW_63, true));
    assertDoesNotThrow(
        () -> validator().applyTransaction(tx, witnessWithoutRedeemer(tx.txId())),
        "validateTotalCollateral runs only unless (null redeemers): Babbage/Rules/Utxo.hs:210-211");
  }

  @Test
  void withRedeemersATotalCollateralOfTwoPow63IsAMismatchNotAnArithmeticError() {
    // Collateral balance 5_000_000 != 2^63: IncorrectTotalCollateralField, carrying the declared
    // value unsigned (written back with writeUInt) -- not the "must be non-negative" error that
    // reading the raw bits as a negative long produced.
    Transaction tx = ConwayTx.decodeBody(body(17, TWO_POW_63, true));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().applyTransaction(tx, witnessWithRedeemer(tx.txId())));
    assertEquals(
        new ConwayApplyTxErr.IncorrectTotalCollateral(5_000_000L, TWO_POW_63),
        e.structuredError().orElse(null),
        e.getMessage());
    assertTrue(e.getMessage().contains("9223372036854775808"), e.getMessage());
  }

  @Test
  void withRedeemersAnOrdinaryMatchingTotalCollateralStillPasses() {
    Transaction tx = ConwayTx.decodeBody(body(17, 5_000_000L, true));
    assertDoesNotThrow(() -> validator().applyTransaction(tx, witnessWithRedeemer(tx.txId())));
  }

  @Test
  void withRedeemersAnOrdinaryMismatchingTotalCollateralStillFails() {
    Transaction tx = ConwayTx.decodeBody(body(17, 4_000_000L, true));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().applyTransaction(tx, witnessWithRedeemer(tx.txId())));
    assertEquals(
        new ConwayApplyTxErr.IncorrectTotalCollateral(5_000_000L, 4_000_000L),
        e.structuredError().orElse(null));
  }

  // ---- fixtures
  // -----------------------------------------------------------------------------------

  private static List<byte[]> segments(byte[] body, boolean valid) {
    byte[] bodies = new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();
    byte[] wits = new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray();
    byte[] aux = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] invalid =
        valid
            ? new CborWriter().writeArrayHeader(0).toByteArray()
            : new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray();
    return List.of(bodies, wits, aux, invalid);
  }

  /** collateralPercentage = 150, no other limit engaged (as the AR2 collateral family test). */
  private static ProtocolParams pp() {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 150);
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(1_000_000L));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator v = new LedgerValidator(utxo, pp());
    return v;
  }

  private static WitnessSet witnessWithRedeemer(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(
        List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, new byte[] {(byte) 0xF6}, null, 1, 1)));
  }

  private static WitnessSet witnessWithoutRedeemer(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
  }
}
