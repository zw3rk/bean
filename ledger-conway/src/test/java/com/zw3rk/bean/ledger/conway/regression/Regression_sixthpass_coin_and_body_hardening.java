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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import java.math.BigInteger;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Sixth-pass hardening (HIGH-02 / HIGH-03 / MEDIUM-01):
 *
 * <ul>
 *   <li><b>HIGH-02</b> — coin body fields (fee key 2, total_collateral key 17, treasury donation
 *       key 22) whose declared CBOR uint is {@code >= 2^63} arrive from {@code readUInt} as a
 *       NEGATIVE {@code long}. The donation case is a genuine accept-invalid: donation is on the
 *       PRODUCED side of value conservation, so a negative value understates {@code produced} and an
 *       unbalanced tx can pass where the node (Coin = Word64 -> Integer, huge positive donation)
 *       rejects. No legal coin nears the ~45e15-lovelace supply, far below {@code 2^63}, so a decode
 *       reject cannot reject-what-the-network-accepts.
 *   <li><b>HIGH-03</b> — trailing bytes after the transaction_body map (the node's {@code
 *       decodeFull} is total). The envelope path bounds the body via {@code readRawItem}; this pins
 *       the public {@link ConwayTx#decodeBody(byte[])} surface.
 *   <li><b>MEDIUM-01</b> — the focused {@code auxDataHash}/{@code scriptDataHash} scans must reject
 *       a duplicate body key like the node's SparseKeyed decode (and like {@code decodeBody}).
 * </ul>
 */
final class Regression_sixthpass_coin_and_body_hardening {

  private static final BigInteger TWO_POW_63 = BigInteger.ONE.shiftLeft(63);
  private static final BigInteger UINT64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A minimal Conway body {0: [one input], 1: [], 2: fee} plus one extra coin key. */
  private static byte[] bodyWithCoinKey(int key, BigInteger value) {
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

  /** A minimal body whose fee itself is {@code fee}. */
  private static byte[] bodyWithFee(BigInteger fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x01))
        .writeUInt(0)
        .writeUInt(1) // outputs
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeInteger(fee)
        .toByteArray();
  }

  private static byte[] validBody() {
    return bodyWithFee(BigInteger.valueOf(170_000));
  }

  // ---- HIGH-02: donation (the real accept-invalid) --------------------------------------------

  @Test
  void donationAtTwoPow63IsRejected() {
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class, () -> ConwayTx.decodeBody(bodyWithCoinKey(22, TWO_POW_63)));
    assertTrue(e.getMessage().contains("donation"), e.getMessage());
  }

  @Test
  void donationAtUint64MaxIsRejected() {
    assertThrows(
        IllegalStateException.class, () -> ConwayTx.decodeBody(bodyWithCoinKey(22, UINT64_MAX)));
  }

  @Test
  void anOrdinaryDonationStillDecodes() {
    assertEquals(1_000_000L, ConwayTx.decodeBody(bodyWithCoinKey(22, BigInteger.valueOf(1_000_000))).donation());
    assertEquals(0L, ConwayTx.decodeBody(bodyWithCoinKey(22, BigInteger.ZERO)).donation());
  }

  // ---- HIGH-02: fee + total_collateral (both reject; consistency) ------------------------------

  @Test
  void feeAtTwoPow63IsRejected() {
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(bodyWithFee(TWO_POW_63)));
    assertTrue(e.getMessage().contains("fee"), e.getMessage());
  }

  @Test
  void anOrdinaryFeeStillDecodes() {
    assertEquals(170_000L, ConwayTx.decodeBody(validBody()).fee());
  }

  @Test
  void totalCollateralAtTwoPow63IsKeptAsRawBits() {
    // cardano-ledger a8202cd7f3 decodes total_collateral as a Coin (Word64) with no version gate
    // (Conway/TxBody.hs:235) and reads it only in validateCollateralEqBalance, reached only with
    // redeemers (Babbage/Rules/Utxo.hs:210-211, :251): the body is valid, so it is not refused at
    // decode. See Regression_cbd_uint64_total_collateral for the rule-level behaviour.
    var tx = ConwayTx.decodeBody(bodyWithCoinKey(17, TWO_POW_63));
    assertEquals(Long.MIN_VALUE, tx.collateral().total());
    assertTrue(tx.collateral().totalPresent());
  }

  @Test
  void anOrdinaryTotalCollateralStillDecodes() {
    assertDoesNotThrow(() -> ConwayTx.decodeBody(bodyWithCoinKey(17, BigInteger.valueOf(5_000_000))));
  }

  // ---- HIGH-03: trailing bytes after the body map ---------------------------------------------

  @Test
  void trailingBytesAfterBodyAreRejected() {
    byte[] good = validBody();
    byte[] withTrailer = Arrays.copyOf(good, good.length + 1);
    withTrailer[good.length] = 0x00; // one extra CBOR item after the map
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(withTrailer));
    assertTrue(e.getMessage().contains("trailing bytes"), e.getMessage());
  }

  @Test
  void aWellFormedBodyWithNoTrailerStillDecodes() {
    assertDoesNotThrow(() -> ConwayTx.decodeBody(validBody()));
  }

  // ---- MEDIUM-01: duplicate body key in the focused aux/script-data scans ----------------------

  @Test
  void auxDataHashRejectsADuplicateKey7() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(7) // auxiliary_data_hash
            .writeBytes(filled(32, 0xAA))
            .writeUInt(7) // duplicate auxiliary_data_hash — node SparseKeyed rejects
            .writeBytes(filled(32, 0xBB))
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> ConwayTx.auxDataHash(body));
  }

  @Test
  void auxDataHashReadsASingleKey7() {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(7)
            .writeBytes(filled(32, 0xAA))
            .toByteArray();
    assertTrue(Arrays.equals(filled(32, 0xAA), ConwayTx.auxDataHash(body)));
  }
}
