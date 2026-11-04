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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: a {@code transaction_body} field whose declared CBOR uint is at or above {@code 2^63}
 * arrives from {@code readUInt} as a <em>negative</em> {@code long}, which is exactly the in-band
 * sentinel {@link ConwayTx} used for "this optional field is absent". Three fields silently lost
 * the rule they exist to trigger, and bean <b>accepted</b> transactions the node rejects.
 *
 * <p>Upstream ground truth, cardano-ledger {@code 9edd1c664054803348e5f9edfa13529e4e844284}:
 *
 * <ul>
 *   <li><b>key 8 {@code invalid_before}</b> — {@code StrictMaybe SlotNo} ({@code SlotNo} is a
 *       {@code Word64}), so {@code 2^64-1} decodes and is kept. The UTXO rule then fails for every
 *       representable slot:
 *       <pre>
 * -- eras/allegra/impl/src/Cardano/Ledger/Allegra/Rules/Utxo.hs:235-237
 * validateOutsideValidityIntervalUTxO slot txb =
 *   failureUnless (inInterval slot (txb ^. vldtTxBodyL)) $
 *     OutsideValidityIntervalUTxO (txb ^. vldtTxBodyL) slot
 *
 * -- eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:504-509
 * inInterval slot (ValidityInterval (SJust bottom) SNothing) = bottom &lt;= slot
 *       </pre>
 *       bean read it as "unconstrained" and admitted the transaction.
 *   <li><b>key 15 {@code network_id}</b> — {@code StrictMaybe Network}, and {@code Network} has
 *       exactly two constructors:
 *       <pre>
 * -- libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:884-904
 * data Network = Testnet | Mainnet
 * word8ToNetwork e
 *   | fromEnum e &gt; fromEnum (maxBound :: Network) = Nothing
 *   | fromEnum e &lt; fromEnum (minBound :: Network) = Nothing
 *   | otherwise = Just $ toEnum (fromEnum e)
 * instance FromCBOR Network where
 *   fromCBOR = do
 *     w8 &lt;- Plain.decodeWord8
 *     case word8ToNetwork w8 of
 *       Nothing -&gt; Plain.cborError $ DecoderErrorCustom "Network" "Unknown network id"
 *       Just n -&gt; pure n
 *       </pre>
 *       so anything outside {@code 0..1} fails the whole decode. bean narrowed the raw uint with
 *       {@code (int)}, so {@code 2^64-1} became {@code -1} ("not declared" — the body network check
 *       skipped) and {@code 0x1_0000_0001} truncated to a perfectly valid-looking {@code 1}.
 *   <li><b>key 21 {@code current_treasury_value}</b> — {@code StrictMaybe Coin}, and {@code Coin}
 *       decodes a full {@code Word64} ({@code instance FromCBOR Coin where fromCBOR = Coin .
 *       toInteger &lt;$&gt; Plain.decodeWord64}, {@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/Coin.hs:107-112}). The LEDGER rule then demands
 *       equality with the real treasury:
 *       <pre>
 * -- eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Ledger.hs:442-454
 * validateTreasuryValue txBody actualTreasuryValue =
 *   case txBody ^. currentTreasuryValueTxBodyL of
 *     SNothing -&gt; pure ()
 *     SJust submittedTreasuryValue -&gt;
 *       failureUnless (submittedTreasuryValue == actualTreasuryValue) $ ConwayTreasuryValueMismatch …
 *       </pre>
 *       The treasury is bounded by the 45e15-lovelace ada supply, far below {@code 2^63}, so such a
 *       transaction is always rejected. bean read it as "not declared", admitted it, and handed the
 *       Plutus script context {@code Nothing} where upstream hands {@code Just
 *       18446744073709551615} ({@code ScriptContextBuilder.java:842}) — a phase-2 divergence on top
 *       of the admission one.
 * </ul>
 *
 * <p><b>key 3 {@code invalid_hereafter} was deliberately unchanged</b> by AR2 on the theory that
 * {@code inInterval slot (ValidityInterval _ (SJust top)) = slot < top} holds for every
 * representable slot when {@code top >= 2^63}, making "unconstrained" the same verdict. Round-2
 * audit item <b>PLT2-1</b> refuted that theory on two paths: on Plutus transactions upstream
 * translates {@code SJust top} through {@code epochInfoSlotToUTCTime}, which fails with {@code
 * TimeTranslationPastHorizon} instead of yielding {@code PosInf}; and {@code
 * NativeScript.InvalidHereafter} compares the bound unsigned. The bound is therefore preserved
 * below (presence flag, unsigned readers), superseding the old unconstrained pin.
 *
 * <p>The fix is per-field range checking at the decode site, <b>not</b> a change to {@code
 * CborReader.readUInt}: upstream accepts values ≥ {@code 2^63} for every genuine {@code Word64}
 * field (fees, coins, quantities), so rejecting them in the reader would be
 * reject-what-the-network- accepts with repo-wide blast radius.
 */
final class Regression_ar2_cbor_uint64_max_aliases_absent_body_field {

  private static final BigInteger UINT64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
  private static final BigInteger TWO_POW_63 = BigInteger.ONE.shiftLeft(63);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal Conway body {0: [one input], 1: [], 2: fee} plus one extra key holding value. */
  private static byte[] bodyWith(int key, BigInteger value) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0) // inputs
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2) // fee
        .writeUInt(170_000)
        .writeUInt(key)
        .writeInteger(value)
        .toByteArray();
  }

  /** The same body without the extra key at all — the genuine "absent" case. */
  private static byte[] bodyWithout() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(170_000)
        .toByteArray();
  }

  /** Sanity: the fixture really does emit a 9-byte major-0 uint of 2^64-1, not a nint. */
  @Test
  void theFixtureEmitsARealUint64Max() {
    byte[] body = bodyWith(8, UINT64_MAX);
    // … 08 1b ff ff ff ff ff ff ff ff
    assertTrue(
        body.length >= 10
            && (body[body.length - 9] & 0xFF) == 0x1B
            && (body[body.length - 1] & 0xFF) == 0xFF,
        "expected a major-type-0 uint with an 8-byte argument");
  }

  // ---- key 8: invalid_before ---------------------------------------------

  @Test
  void invalidBeforeAtUint64MaxIsPreservedNotDropped() {
    Transaction tx = ConwayTx.decodeBody(bodyWith(8, UINT64_MAX));
    assertTrue(tx.validityInterval().start().isPresent(), "declared 2^64-1 must stay present");
    assertEquals(-1L, tx.validityInterval().start().getAsLong());
  }

  @Test
  void invalidBeforeAtTwoPow63IsPreservedToo() {
    Transaction tx = ConwayTx.decodeBody(bodyWith(8, TWO_POW_63));
    assertTrue(tx.validityInterval().start().isPresent(), "declared 2^63 must stay present");
    assertEquals(Long.MIN_VALUE, tx.validityInterval().start().getAsLong());
  }

  @Test
  void anOrdinaryInvalidBeforeStillDecodes() {
    // Over-rejection control: a normal value is unchanged.
    Transaction tx = ConwayTx.decodeBody(bodyWith(8, BigInteger.valueOf(1_000_000)));
    assertTrue(tx.validityInterval().start().isPresent());
    assertEquals(1_000_000L, tx.validityInterval().start().getAsLong());
    // And zero — the value adjacent to "absent" — is still read as PRESENT.
    Transaction zero = ConwayTx.decodeBody(bodyWith(8, BigInteger.ZERO));
    assertTrue(zero.validityInterval().start().isPresent(), "invalid_before = 0 is declared");
    assertEquals(0L, zero.validityInterval().start().getAsLong());
  }

  @Test
  void anAbsentInvalidBeforeStillDecodes() {
    Transaction tx = ConwayTx.decodeBody(bodyWithout());
    assertTrue(tx.validityInterval().start().isEmpty(), "no key 8 => no lower bound");
    assertTrue(tx.validityInterval().end().isEmpty(), "no key 3 => no upper bound");
  }

  // ---- key 15: network_id ------------------------------------------------

  @Test
  void networkIdAtUint64MaxIsRejected() {
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> ConwayTx.decodeBody(bodyWith(15, UINT64_MAX)));
    assertTrue(e.getMessage().contains("network_id"), e.getMessage());
  }

  @Test
  void networkIdAliasingAValidValueThroughIntTruncationIsRejected() {
    // 0x1_0000_0001 narrows to 1 — bean used to accept it AS mainnet.
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(bodyWith(15, BigInteger.valueOf(0x1_0000_0001L))));
    // 0x1_0000_0000 narrows to 0 — likewise accepted as testnet.
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBody(bodyWith(15, BigInteger.valueOf(0x1_0000_0000L))));
  }

  @Test
  void anOutOfRangeSmallNetworkIdIsRejected() {
    assertThrows(
        IllegalStateException.class, () -> ConwayTx.decodeBody(bodyWith(15, BigInteger.TWO)));
  }

  @Test
  void bothRealNetworkIdsStillDecode() {
    // Over-rejection control.
    assertEquals(0, ConwayTx.decodeBody(bodyWith(15, BigInteger.ZERO)).networkId());
    assertEquals(1, ConwayTx.decodeBody(bodyWith(15, BigInteger.ONE)).networkId());
    assertEquals(-1, ConwayTx.decodeBody(bodyWithout()).networkId(), "absent stays -1");
  }

  // ---- key 21: current_treasury_value ------------------------------------

  @Test
  void currentTreasuryValueAtUint64MaxIsPresentNotAbsent() {
    // The Word64 is accepted by the decoder (Conway/TxBody.hs:254); the raw bits equal the old
    // absent sentinel -1, so presence is its own flag. The ledger compares the value only on the
    // Phase2Valid arm (Conway/Rules/Ledger.hs:377-379). See
    // Regression_cbd_uint64_current_treasury_value for the rule-level behaviour.
    Transaction tx = ConwayTx.decodeBody(bodyWith(21, UINT64_MAX));
    assertTrue(tx.currentTreasuryValuePresent());
    assertEquals(-1L, tx.currentTreasuryValue());
  }

  @Test
  void anOrdinaryCurrentTreasuryValueStillDecodes() {
    // Over-rejection control, including the 0-vs-absent boundary.
    assertEquals(
        1_500_000_000_000L,
        ConwayTx.decodeBody(bodyWith(21, BigInteger.valueOf(1_500_000_000_000L)))
            .currentTreasuryValue());
    assertEquals(0L, ConwayTx.decodeBody(bodyWith(21, BigInteger.ZERO)).currentTreasuryValue());
    assertEquals(-1L, ConwayTx.decodeBody(bodyWithout()).currentTreasuryValue(), "absent stays -1");
  }

  // ---- key 3: invalid_hereafter, preserved per PLT2-1 --------------

  @Test
  void invalidHereafterAtUint64MaxIsPreservedNotDropped() {
    // PLT2-1 supersedes the old unconstrained pin: upstream keeps `SJust top` (the horizon
    // translation rejects it on Plutus txs with TimeTranslationPastHorizon, and timelocks read
    // it unsigned), so the bound must survive decode. The raw bits equal the old -1 sentinel,
    // which is why presence is a separate flag.
    Transaction tx = ConwayTx.decodeBody(bodyWith(3, UINT64_MAX));
    assertTrue(tx.validityInterval().end().isPresent(), "declared 2^64-1 must stay present");
    assertEquals(-1L, tx.validityInterval().end().getAsLong());
  }

  @Test
  void invalidHereafterAtTwoPow63IsPreservedToo() {
    // The whole [2^63, 2^64-1] range used to alias the sentinel, not just -1.
    Transaction tx = ConwayTx.decodeBody(bodyWith(3, TWO_POW_63));
    assertTrue(tx.validityInterval().end().isPresent(), "declared 2^63 must stay present");
    assertEquals(Long.MIN_VALUE, tx.validityInterval().end().getAsLong());
  }

  @Test
  void anOrdinaryInvalidHereafterStillDecodes() {
    Transaction tx = ConwayTx.decodeBody(bodyWith(3, BigInteger.valueOf(2_000_000)));
    assertTrue(tx.validityInterval().end().isPresent());
    assertEquals(2_000_000L, tx.validityInterval().end().getAsLong());
  }
}
