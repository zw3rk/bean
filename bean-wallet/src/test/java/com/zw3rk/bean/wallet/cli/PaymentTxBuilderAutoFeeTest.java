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
package com.zw3rk.bean.wallet.cli;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.wallet.core.BuildResult;
import com.zw3rk.bean.wallet.core.BuiltTransaction;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Auto-fee build+sign tests for {@link PaymentTxBuilder#buildSendAuto}/{@link
 * PaymentTxBuilder#buildBraidAuto} (P1-b, {@code lode/plan/bean-wallet-gaps.md} gap 5): the exact
 * size-based fee comes from {@link TransactionBuilder}'s already-tested fixpoint ({@code
 * TransactionBuilderExplicitTest}, {@code Regression_tx_fee_covers_full_signed_size}) — these tests
 * prove {@link PaymentTxBuilder} wires it through correctly (byte-identical body/fee to calling
 * {@link TransactionBuilder} directly) while the signing/key-ownership contract from {@link
 * PaymentTxBuilderTest} still holds, and that the resolved fee is genuinely size-based (not the old
 * flat 200_000 default).
 */
class PaymentTxBuilderAutoFeeTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] SKEY = filled(32, 0x2a);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SKEY);
  private static final byte[] FROM_ADDR = enterpriseAddr(Blake2b.hash224(VKEY));
  private static final byte[] TO_ADDR = enterpriseAddr(filled(28, 0x99));
  private static final byte[] UTXO_TXID = filled(32, 0x11);

  private static final long MIN_FEE_A = TransactionBuilder.DEFAULT_MIN_FEE_A;
  private static final long MIN_FEE_B = TransactionBuilder.DEFAULT_MIN_FEE_B;

  private static byte[] filled(int len, int b) {
    byte[] out = new byte[len];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /** Testnet enterprise address: header 0x60 (payment key hash, network 0) + 28-byte hash. */
  private static byte[] enterpriseAddr(byte[] keyHash28) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(keyHash28, 0, addr, 1, 28);
    return addr;
  }

  private static CoinSelector.Utxo utxo(byte[] txId, int ix, long lovelace) {
    return new CoinSelector.Utxo(txId, ix, lovelace, FROM_ADDR);
  }

  // --- send ---

  @Test
  void sendAuto_matches_TransactionBuilder_build_body_and_fee() {
    List<CoinSelector.Utxo> utxos = List.of(utxo(UTXO_TXID, 0, 10_000_000));

    PaymentTxBuilder.BuiltTx tx =
        PaymentTxBuilder.buildSendAuto(
            utxos, FROM_ADDR, TO_ADDR, 2_000_000, MIN_FEE_A, MIN_FEE_B, SKEY);

    BuiltTransaction oracle =
        assertInstanceOf(
                BuildResult.Built.class,
                TransactionBuilder.build(
                    utxos, TO_ADDR, 2_000_000, FROM_ADDR, MIN_FEE_A, MIN_FEE_B, 0))
            .transaction();

    assertArrayEquals(
        oracle.bodyCbor(), tx.body(), "buildSendAuto must produce TransactionBuilder.build's body");
    assertEquals(oracle.fee(), tx.fee());
    assertNotEquals(200_000, tx.fee(), "auto fee must not be the old flat default");
  }

  @Test
  void sendAuto_balance_identity_holds() {
    List<CoinSelector.Utxo> utxos = List.of(utxo(UTXO_TXID, 0, 10_000_000));
    PaymentTxBuilder.BuiltTx tx =
        PaymentTxBuilder.buildSendAuto(
            utxos, FROM_ADDR, TO_ADDR, 2_000_000, MIN_FEE_A, MIN_FEE_B, SKEY);

    long outputs = tx.outputs().stream().mapToLong(o -> o.lovelace()).sum();
    assertEquals(10_000_000, outputs + tx.fee(), "inputs = outputs + fee");
    assertEquals(2_000_000, tx.outputs().get(0).lovelace(), "output 0 pays the recipient");
    assertArrayEquals(TO_ADDR, tx.outputs().get(0).address());
  }

  @Test
  void sendAuto_signature_verifies_against_derived_vkey() {
    PaymentTxBuilder.BuiltTx tx =
        PaymentTxBuilder.buildSendAuto(
            List.of(utxo(UTXO_TXID, 0, 10_000_000)),
            FROM_ADDR,
            TO_ADDR,
            2_000_000,
            MIN_FEE_A,
            MIN_FEE_B,
            SKEY);
    CborReader r = new CborReader(MemorySegment.ofArray(tx.fullTx()));
    assertEquals(4, r.readArrayHeader());
    r.skipValue(); // body
    r.readMapHeader();
    assertEquals(0, r.readUInt());
    assertEquals(1, r.readArrayHeader(), "exactly one witness for one signing key");
    assertEquals(2, r.readArrayHeader());
    byte[] vkey = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] sig = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    assertArrayEquals(VKEY, vkey, "witness carries the key derived from the skey");
    assertTrue(Ed25519.verify(vkey, tx.txId(), sig), "signature is over the txid");
  }

  @Test
  void sendAuto_fee_scales_with_input_count_not_flat() {
    // A single-input send vs a three-input send at the SAME amount (largest-first must pull in
    // all three to cover the target, each individually too small alone): the auto fee must grow
    // with the extra witness + input bytes, unlike a flat fee. Sized with headroom (27 ADA in vs
    // 20 ADA out) so the three-input case's change comfortably clears the 1-ADA min-UTxO dust
    // floor regardless of the exact fee.
    long amount = 20_000_000;
    PaymentTxBuilder.BuiltTx oneInput =
        PaymentTxBuilder.buildSendAuto(
            List.of(utxo(filled(32, 0x01), 0, 50_000_000)),
            FROM_ADDR,
            TO_ADDR,
            amount,
            MIN_FEE_A,
            MIN_FEE_B,
            SKEY);
    List<CoinSelector.Utxo> threeInputs =
        List.of(
            utxo(filled(32, 0x01), 0, 9_000_000),
            utxo(filled(32, 0x02), 1, 9_000_000),
            utxo(filled(32, 0x03), 2, 9_000_000));
    PaymentTxBuilder.BuiltTx threeInputTx =
        PaymentTxBuilder.buildSendAuto(
            threeInputs, FROM_ADDR, TO_ADDR, amount, MIN_FEE_A, MIN_FEE_B, SKEY);

    assertEquals(1, oneInput.inputs().size());
    assertEquals(3, threeInputTx.inputs().size(), "largest-first needed all three inputs");
    assertTrue(
        threeInputTx.fee() > oneInput.fee(),
        "more inputs -> a bigger signed size -> a bigger auto fee: "
            + threeInputTx.fee()
            + " vs "
            + oneInput.fee());
  }

  @Test
  void sendAuto_insufficient_funds_rejected() {
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                PaymentTxBuilder.buildSendAuto(
                    List.of(utxo(UTXO_TXID, 0, 1_000_000)),
                    FROM_ADDR,
                    TO_ADDR,
                    2_000_000,
                    MIN_FEE_A,
                    MIN_FEE_B,
                    SKEY));
    assertTrue(e.getMessage().toLowerCase().contains("insufficient"), e.getMessage());
  }

  @Test
  void sendAuto_key_not_owning_from_address_rejected() {
    byte[] otherAddr = enterpriseAddr(filled(28, 0x42));
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                PaymentTxBuilder.buildSendAuto(
                    List.of(new CoinSelector.Utxo(UTXO_TXID, 0, 10_000_000, otherAddr)),
                    otherAddr,
                    TO_ADDR,
                    2_000_000,
                    MIN_FEE_A,
                    MIN_FEE_B,
                    SKEY));
    assertTrue(e.getMessage().contains("does not own"), e.getMessage());
  }

  // --- braid ---

  @Test
  void braidAuto_hop1_matches_TransactionBuilder_buildExplicit() {
    CoinSelector.Utxo start = utxo(UTXO_TXID, 3, 100_000_000);
    List<PaymentTxBuilder.BuiltTx> chain =
        PaymentTxBuilder.buildBraidAuto(
            List.of(start), FROM_ADDR, 1, 2_000_000, MIN_FEE_A, MIN_FEE_B, SKEY);

    BuiltTransaction oracle =
        assertInstanceOf(
                BuildResult.Built.class,
                TransactionBuilder.buildExplicit(
                    List.of(start),
                    FROM_ADDR,
                    2_000_000,
                    FROM_ADDR,
                    false,
                    MIN_FEE_A,
                    MIN_FEE_B,
                    0))
            .transaction();

    assertArrayEquals(oracle.bodyCbor(), chain.get(0).body());
    assertEquals(oracle.fee(), chain.get(0).fee());
    assertNotEquals(200_000, chain.get(0).fee(), "auto fee must not be the old flat default");
  }

  @Test
  void braidAuto_chains_by_value_across_hops() {
    List<PaymentTxBuilder.BuiltTx> chain =
        PaymentTxBuilder.buildBraidAuto(
            List.of(utxo(UTXO_TXID, 3, 100_000_000)),
            FROM_ADDR,
            4,
            2_000_000,
            MIN_FEE_A,
            MIN_FEE_B,
            SKEY);
    assertEquals(4, chain.size());
    // tx_1 spends the given UTxO (the largest — here the only one).
    assertArrayEquals(UTXO_TXID, chain.get(0).inputs().get(0).txId());
    assertEquals(3, chain.get(0).inputs().get(0).index());
    // Every hop's balance holds, txids are distinct, and tx_i spends tx_{i-1}'s id (the exact
    // output index is a buildExplicit implementation detail — see PaymentTxBuilder's javadoc —
    // so this checks it spends the RIGHT tx, not a hardcoded index).
    Set<String> txids = new HashSet<>();
    for (int i = 0; i < chain.size(); i++) {
      PaymentTxBuilder.BuiltTx tx = chain.get(i);
      assertTrue(txids.add(HEX.formatHex(tx.txId())), "txids must be distinct");
      long outSum = tx.outputs().stream().mapToLong(o -> o.lovelace()).sum();
      assertTrue(
          tx.outputs().stream().anyMatch(o -> o.lovelace() == 2_000_000),
          "one output is exactly the self-payment amount");
      if (i > 0) {
        assertArrayEquals(
            chain.get(i - 1).txId(),
            tx.inputs().get(0).txId(),
            "tx_" + (i + 1) + " must spend tx_" + i + "'s id");
      }
      assertTrue(outSum + tx.fee() <= 100_000_000, "never spends more than the chain started with");
    }
  }

  @Test
  void braidAuto_key_not_owning_address_rejected() {
    byte[] otherAddr = enterpriseAddr(filled(28, 0x42));
    assertThrows(
        IllegalStateException.class,
        () ->
            PaymentTxBuilder.buildBraidAuto(
                List.of(new CoinSelector.Utxo(UTXO_TXID, 0, 100_000_000, otherAddr)),
                otherAddr,
                2,
                2_000_000,
                MIN_FEE_A,
                MIN_FEE_B,
                SKEY));
  }

  @Test
  void braidAuto_with_no_utxo_rejected() {
    assertThrows(
        IllegalStateException.class,
        () ->
            PaymentTxBuilder.buildBraidAuto(
                List.of(), FROM_ADDR, 2, 2_000_000, MIN_FEE_A, MIN_FEE_B, SKEY));
  }

  @Test
  void braidAuto_running_dry_names_the_failing_hop() {
    // amount alone (5 ADA) exceeds the single 2-ADA UTxO — hop 1/3 fails outright, regardless of
    // fee, and the message names which hop.
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                PaymentTxBuilder.buildBraidAuto(
                    List.of(utxo(UTXO_TXID, 0, 2_000_000)),
                    FROM_ADDR,
                    3,
                    5_000_000,
                    MIN_FEE_A,
                    MIN_FEE_B,
                    SKEY));
    assertTrue(e.getMessage().contains("hop 1/3"), e.getMessage());
    assertTrue(e.getMessage().toLowerCase().contains("insufficient"), e.getMessage());
  }

  // --- flood (auto fee) ---

  @Test
  void floodHopAuto_matches_TransactionBuilder_buildExplicit() {
    CoinSelector.Utxo start = utxo(UTXO_TXID, 3, 100_000_000);
    var maybeTx =
        PaymentTxBuilder.buildFloodHopAuto(start, FROM_ADDR, 2_000_000, MIN_FEE_A, MIN_FEE_B, SKEY);
    assertTrue(maybeTx.isPresent());

    BuiltTransaction oracle =
        assertInstanceOf(
                BuildResult.Built.class,
                TransactionBuilder.buildExplicit(
                    List.of(start),
                    FROM_ADDR,
                    2_000_000,
                    FROM_ADDR,
                    false,
                    MIN_FEE_A,
                    MIN_FEE_B,
                    0))
            .transaction();

    assertArrayEquals(oracle.bodyCbor(), maybeTx.get().body());
    assertEquals(oracle.fee(), maybeTx.get().fee());
    assertNotEquals(200_000, maybeTx.get().fee(), "auto fee must not be the old flat default");
  }

  @Test
  void floodHopAuto_output_shape_is_fixed_amount_then_change() {
    var maybeTx =
        PaymentTxBuilder.buildFloodHopAuto(
            utxo(UTXO_TXID, 0, 100_000_000), FROM_ADDR, 2_000_000, MIN_FEE_A, MIN_FEE_B, SKEY);
    PaymentTxBuilder.BuiltTx tx = maybeTx.orElseThrow();
    assertEquals(2, tx.outputs().size());
    assertEquals(2_000_000, tx.outputs().get(0).lovelace(), "output 0 is the self-payment");
    assertTrue(tx.outputs().get(1).lovelace() > 0, "output 1 is the chain-forward change");
  }

  @Test
  void floodHopAuto_chains_across_repeated_calls_without_requery() {
    CoinSelector.Utxo working = utxo(UTXO_TXID, 3, 100_000_000);
    Set<String> txids = new HashSet<>();
    for (int i = 0; i < 5; i++) {
      var maybeTx =
          PaymentTxBuilder.buildFloodHopAuto(
              working, FROM_ADDR, 2_000_000, MIN_FEE_A, MIN_FEE_B, SKEY);
      assertTrue(maybeTx.isPresent(), "hop " + i + " must still be funded");
      PaymentTxBuilder.BuiltTx tx = maybeTx.get();
      assertTrue(txids.add(HEX.formatHex(tx.txId())), "txids must be distinct");
      if (i > 0) {
        assertArrayEquals(
            working.txId(),
            tx.inputs().get(0).txId(),
            "hop " + i + " must spend the prior remainder");
        assertEquals(1, tx.inputs().get(0).index(), "…at output index 1");
      }
      working = new CoinSelector.Utxo(tx.txId(), 1, tx.outputs().get(1).lovelace(), FROM_ADDR);
    }
  }

  @Test
  void floodHopAuto_exhaustion_returns_empty_not_an_exception() {
    var maybeTx =
        PaymentTxBuilder.buildFloodHopAuto(
            utxo(UTXO_TXID, 0, 1_000_000), FROM_ADDR, 2_000_000, MIN_FEE_A, MIN_FEE_B, SKEY);
    assertTrue(maybeTx.isEmpty(), "an exhausted UTxO must report Optional.empty(), not throw");
  }

  // --- flood roll-forward (auto fee, P1: non-siphoning fuel) ---

  @Test
  void floodRollHopAuto_matches_TransactionBuilder_buildExplicit_sendAll() {
    // buildFloodRollHopAuto is a thin wrapper over buildExplicit(sendAll=true) — that mode already
    // computes exactly amount = totalInput - fee, change = 0 (the single rolling output), so this
    // proves the wiring is byte-identical to calling the oracle directly.
    CoinSelector.Utxo start = utxo(UTXO_TXID, 3, 100_000_000);
    var maybeTx =
        PaymentTxBuilder.buildFloodRollHopAuto(start, FROM_ADDR, MIN_FEE_A, MIN_FEE_B, SKEY);
    assertTrue(maybeTx.isPresent());

    BuiltTransaction oracle =
        assertInstanceOf(
                BuildResult.Built.class,
                TransactionBuilder.buildExplicit(
                    List.of(start), FROM_ADDR, 0, FROM_ADDR, true, MIN_FEE_A, MIN_FEE_B, 0))
            .transaction();

    assertArrayEquals(oracle.bodyCbor(), maybeTx.get().body());
    assertEquals(oracle.fee(), maybeTx.get().fee());
  }

  @Test
  void floodRollHopAuto_single_output_conserves_value() {
    CoinSelector.Utxo start = utxo(UTXO_TXID, 0, 100_000_000);
    PaymentTxBuilder.BuiltTx tx =
        PaymentTxBuilder.buildFloodRollHopAuto(start, FROM_ADDR, MIN_FEE_A, MIN_FEE_B, SKEY)
            .orElseThrow();
    assertEquals(1, tx.outputs().size(), "roll-forward auto hop has exactly one output");
    assertArrayEquals(FROM_ADDR, tx.outputs().get(0).address());
    assertEquals(
        100_000_000,
        tx.outputs().get(0).lovelace() + tx.fee(),
        "value conservation: input == output + fee");
    assertNotEquals(200_000, tx.fee(), "auto fee must not be a flat default");
  }

  @Test
  void floodRollHopAuto_chains_off_output_zero_without_requery() {
    CoinSelector.Utxo working = utxo(UTXO_TXID, 3, 100_000_000);
    Set<String> txids = new HashSet<>();
    for (int i = 0; i < 5; i++) {
      var maybeTx =
          PaymentTxBuilder.buildFloodRollHopAuto(working, FROM_ADDR, MIN_FEE_A, MIN_FEE_B, SKEY);
      assertTrue(maybeTx.isPresent(), "hop " + i + " must still be funded");
      PaymentTxBuilder.BuiltTx tx = maybeTx.get();
      assertTrue(txids.add(HEX.formatHex(tx.txId())), "txids must be distinct");
      if (i > 0) {
        assertArrayEquals(
            working.txId(), tx.inputs().get(0).txId(), "hop " + i + " must spend the prior output");
        assertEquals(0, tx.inputs().get(0).index(), "roll-forward always chains off output 0");
      }
      working = new CoinSelector.Utxo(tx.txId(), 0, tx.outputs().get(0).lovelace(), FROM_ADDR);
    }
  }

  @Test
  void floodRollHopAuto_exhaustion_returns_empty_not_an_exception() {
    var maybeTx =
        PaymentTxBuilder.buildFloodRollHopAuto(
            utxo(UTXO_TXID, 0, 900_000), FROM_ADDR, MIN_FEE_A, MIN_FEE_B, SKEY);
    assertTrue(maybeTx.isEmpty(), "an exhausted UTxO must report Optional.empty(), not throw");
  }
}
