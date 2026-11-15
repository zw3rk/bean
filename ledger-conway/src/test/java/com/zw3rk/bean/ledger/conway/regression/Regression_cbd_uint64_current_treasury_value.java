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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * A {@code current_treasury_value} (key 21) of 2^63 or more is a {@code Word64} the Haskell decoder
 * accepts, and a transaction the ledger rules can accept: bean must keep the value (raw 64 bits)
 * and read it unsigned, not refuse the body at decode time.
 *
 * <p>Upstream (cardano-ledger {@code a8202cd7f3}, Dijkstra at the Leios pin {@code d93c6546}):
 *
 * <ul>
 *   <li>{@code Coin}: {@code fromCBOR = Coin . toInteger <$> decodeWord64}
 *       (libs/cardano-ledger-core/.../Coin.hs:108-112); the body fields are plain {@code Coin}
 *       (Conway/TxBody.hs:235, :254) with no protocol-version gate.
 *   <li>key 21 is compared by {@code validateTreasuryValue}, which the LEDGER rule runs only on the
 *       {@code Phase2Valid} arm (Conway/Rules/Ledger.hs:377-379), so an {@code is_valid = false}
 *       transaction is valid with any current_treasury_value.
 * </ul>
 *
 * Mirrors the key-21 shape of {@code dijkstra:transaction/valid/00034-...}; only that key is set so
 * the body decodes under the fee, invalid_before and donation refusals that stay.
 */
final class Regression_cbd_uint64_current_treasury_value {

  private static final long TWO_POW_63 = Long.MIN_VALUE; // raw bits of 2^63
  private static final long UINT64_MAX = -1L; // raw bits of 2^64 - 1

  private static final long TREASURY = 1_500_000_000_000_000L;
  private static final long EPOCH_LENGTH = 86_400;
  private static final long EPOCH = 500;
  private static final long SLOT = EPOCH * EPOCH_LENGTH + 17;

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

  // ---- key 21: decode, presence
  // --------------------------------------------------------------------

  @Test
  void currentTreasuryValueOfTwoPow63IsKeptAndPresent() {
    Transaction tx = ConwayTx.decodeBody(body(21, TWO_POW_63));
    assertEquals(TWO_POW_63, tx.currentTreasuryValue());
    assertTrue(tx.currentTreasuryValuePresent());
  }

  @Test
  void currentTreasuryValueOfUint64MaxIsPresentNotAbsent() {
    // The raw bits of 2^64-1 equal the old "absent" sentinel (-1): presence is a flag now.
    Transaction tx = ConwayTx.decodeBody(body(21, UINT64_MAX));
    assertTrue(tx.currentTreasuryValuePresent());
    assertFalse(ConwayTx.decodeBody(body(-1, 0)).currentTreasuryValuePresent(), "absent");
    assertEquals(-1L, ConwayTx.decodeBody(body(-1, 0)).currentTreasuryValue(), "absent stays -1");
    assertTrue(ConwayTx.decodeBody(body(21, 0)).currentTreasuryValuePresent(), "SJust 0");
  }

  // ---- key 21: the treasury rule (Phase2Valid arm only)
  // -------------------------------------------

  @Test
  void admissionRejectsADeclaredTreasuryOfTwoPow63() {
    Transaction tx = ConwayTx.decodeBody(body(21, TWO_POW_63));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().applyTransaction(tx, new WitnessSet(List.of())));
    assertEquals(
        new ConwayApplyTxErr.TreasuryValueMismatch(TREASURY, TWO_POW_63),
        e.structuredError().orElse(null),
        e.getMessage());
    assertTrue(e.getMessage().contains("9223372036854775808"), e.getMessage());
  }

  @Test
  void admissionRejectsADeclaredTreasuryOfUint64MaxAsAMismatchNotAsUndeclared() {
    Transaction tx = ConwayTx.decodeBody(body(21, UINT64_MAX));
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator().applyTransaction(tx, new WitnessSet(List.of())));
    assertEquals(
        new ConwayApplyTxErr.TreasuryValueMismatch(TREASURY, UINT64_MAX),
        e.structuredError().orElse(null));
  }

  @Test
  void aChainValidBlockTransactionIsJudgedWhenEnforced() {
    Transaction tx = ConwayTx.decodeBody(body(21, TWO_POW_63));
    LedgerValidator v = validator();
    v.setBlockEnforce(MonitoredRule.TREASURY_VALUE, true);
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> v.applyBlockTransaction(blockTx(tx, true), SLOT));
    assertEquals(
        new ConwayApplyTxErr.TreasuryValueMismatch(TREASURY, TWO_POW_63),
        e.structuredError().orElse(null));
  }

  @Test
  void aChainInvalidBlockTransactionWithTreasuryOfTwoPow63IsNotJudged() {
    // validateTreasuryValue runs on the Phase2Valid arm only (Conway/Rules/Ledger.hs:377-379).
    Transaction tx = ConwayTx.decodeBody(body(21, TWO_POW_63, true));
    LedgerValidator v = validator();
    v.setBlockEnforce(MonitoredRule.TREASURY_VALUE, true);
    assertDoesNotThrow(() -> v.applyBlockTransaction(blockTx(tx, false), SLOT));
  }

  @Test
  void aBlockCarryingTreasuryOfTwoPow63OnAnInvalidTransactionIsDecoded() {
    ConwayBlockBody block = ConwayBlockBody.decode(segments(body(21, TWO_POW_63), false));
    ConwayBlockBody.BlockTransaction bt = block.transactions().get(0);
    assertTrue(bt.decoded());
    assertFalse(bt.valid());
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

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, boolean valid) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, valid);
  }

  private static OptionalLong treasuryInEpoch(long epoch) {
    return epoch < 0 || epoch == EPOCH ? OptionalLong.of(TREASURY) : OptionalLong.empty();
  }

  private static LedgerValidator validator() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(SPENT, UtxoEntry.ofCoin(1_000_000L));
    utxo.put(COLLATERAL, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator v = new LedgerValidator(utxo);
    v.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    v.setTreasury(Regression_cbd_uint64_current_treasury_value::treasuryInEpoch);
    return v;
  }
}
