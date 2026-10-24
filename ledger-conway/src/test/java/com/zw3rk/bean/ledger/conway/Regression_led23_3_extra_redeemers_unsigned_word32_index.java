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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * LED23-3: an extraneous redeemer whose {@code Word32} index is in the upper half ({@code
 * 0x8000_0000 .. 0xFFFF_FFFF}) keeps its unsigned value in the {@code ExtraneousRedeemers}
 * structured rejection and round-trips through the codec as a {@code Word32}.
 *
 * <p>The plan's {@code Pointer} carries the index as an {@code int}; widening it to {@code long}
 * sign-extends an upper-half index into a negative value, which the codec then encodes as an 8-byte
 * {@code uint64} outside {@code Word32} (upstream decodes it with a {@code Word32} decoder, {@code
 * Cardano/Ledger/Conway/Scripts.hs:202-209}). The ({@code -}) test feeds a plan a redeemer at index
 * {@code 0x8000_0000} and asserts the rejection carries {@code pointer.index() == 0x8000_0000L}
 * (positive, not {@code -2147483648L}). The ({@code +}) test round-trips that structured rejection
 * through {@link HardForkApplyTxErrCodec} and asserts the index survives within {@code Word32}.
 */
final class Regression_led23_3_extra_redeemers_unsigned_word32_index {

  private static final int UPPER_HALF_INDEX = (int) 0x8000_0000L;
  private static final long UNSIGNED_INDEX = 0x8000_0000L;

  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A plain key-locked transaction: it needs no scripts, so any redeemer is extraneous. */
  private static Transaction tx(byte[] txId, Transaction.Input spent, long coin) {
    return new Transaction(
        txId,
        List.of(spent),
        List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin))),
        0);
  }

  private static WitnessSet witnesses(byte[] txId, WitnessSet.Redeemer redeemer) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(
        List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(redeemer));
  }

  private static ConwayApplyTxErr.ExtraneousRedeemers extraneousAt(int index) {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {0x23, 0x31});
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(1_000_000));
    WitnessSet wits =
        witnesses(
            txId,
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, index, new byte[] {(byte) 0x80}, new byte[0], 0, 0));
    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> ScriptPurposePlan.build(tx(txId, spent, 1_000_000), wits, utxo, 10));
    assertTrue(
        refused.getMessage().contains("extraneous redeemer"),
        "the plan reports the extra redeemer, was: " + refused.getMessage());
    return assertInstanceOf(
        ConwayApplyTxErr.ExtraneousRedeemers.class,
        refused.structuredError().orElseThrow(() -> new AssertionError("a structured rejection")),
        "the rejection is structured");
  }

  // ---- (-) -------------------------------------------------------------------------------

  /**
   * (−) The upper-half index is not sign-extended: the pointer carries {@code 0x8000_0000L}, not
   * {@code -2147483648L}.
   */
  @Test
  void upperHalfWord32IndexIsKeptUnsigned() {
    ConwayApplyTxErr.ExtraneousRedeemers rejected = extraneousAt(UPPER_HALF_INDEX);
    assertEquals(1, rejected.pointers().size(), "the one extraneous redeemer is carried");
    ConwayApplyTxErr.RedeemerPointer pointer = rejected.pointers().get(0);
    assertEquals(0, pointer.purpose(), "SPEND tag ordinal");
    assertEquals(UNSIGNED_INDEX, pointer.index(), "the Word32 index keeps its unsigned value");
    assertTrue(pointer.index() > 0, "positive, not sign-extended");
  }

  // ---- (+) -------------------------------------------------------------------------------

  /** (+) The unsigned index round-trips through the reject codec within {@code Word32}. */
  @Test
  void upperHalfWord32IndexRoundTripsThroughTheCodec() {
    ConwayApplyTxErr.ExtraneousRedeemers rejected = extraneousAt(UPPER_HALF_INDEX);
    byte[] cbor = HardForkApplyTxErrCodec.encode(rejected);
    ConwayApplyTxErr.ExtraneousRedeemers back =
        assertInstanceOf(
            ConwayApplyTxErr.ExtraneousRedeemers.class,
            HardForkApplyTxErrCodec.decodeFirst(cbor)
                .orElseThrow(() -> new AssertionError("the rejection decodes")));
    assertEquals(1, back.pointers().size(), "the one extraneous redeemer survives the round-trip");
    assertEquals(0, back.pointers().get(0).purpose(), "SPEND tag ordinal");
    assertEquals(
        UNSIGNED_INDEX, back.pointers().get(0).index(), "the Word32 index survives the round-trip");
  }
}
