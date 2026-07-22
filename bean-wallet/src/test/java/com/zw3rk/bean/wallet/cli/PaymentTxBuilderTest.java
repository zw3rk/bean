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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.wallet.core.CoinSelector;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Deterministic build tests for {@link PaymentTxBuilder}: fixed inputs produce a known body (the
 * expected CBOR is hand-assembled hex, independent of the production encoder — synthetic ground
 * truth), the change math is exact, the signature verifies against the derived vkey, and the braid
 * chain links tx_i to tx_{i-1}'s output 0. Negative: insufficient funds and a chain that runs dry
 * are rejected up-front; a signing key that does not own the source address is refused.
 */
class PaymentTxBuilderTest {

  private static final HexFormat HEX = HexFormat.of();

  /** Fixed ed25519 seed — every value derived from it is deterministic. */
  private static final byte[] SKEY = filled(32, 0x2a);

  /** The vkey the seed derives, and the testnet enterprise address that vkey owns. */
  private static final byte[] VKEY = Ed25519.derivePublicKey(SKEY);

  private static final byte[] FROM_ADDR = enterpriseAddr(Blake2b.hash224(VKEY));
  private static final byte[] TO_ADDR = enterpriseAddr(filled(28, 0x99));

  private static final byte[] UTXO_TXID = filled(32, 0x11);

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
  void send_builds_known_body_bytes_and_txid() {
    // 10 ADA in, send 2 ADA, fee 0.2 ADA => change 7.8 ADA back to FROM_ADDR.
    PaymentTxBuilder.BuiltTx tx =
        PaymentTxBuilder.buildSend(
            List.of(utxo(UTXO_TXID, 0, 10_000_000)), FROM_ADDR, TO_ADDR, 2_000_000, 200_000, SKEY);

    // Hand-assembled expected body CBOR (independent of TxCborEncoder):
    //   {0: [[txid, 0]], 1: [{0: to, 1: 2000000}, {0: from, 1: 7800000}], 2: 200000}
    String expectedBody =
        "a3" // map(3)
            + "00" // key 0: inputs
            + "8182" // [[
            + "5820"
            + HEX.formatHex(UTXO_TXID)
            + "00" // txid, index 0
            + "01" // key 1: outputs
            + "82" // array(2)
            + "a2"
            + "00"
            + "581d"
            + HEX.formatHex(TO_ADDR)
            + "01"
            + "1a001e8480" // 2 ADA
            + "a2"
            + "00"
            + "581d"
            + HEX.formatHex(FROM_ADDR)
            + "01"
            + "1a007704c0" // 7.8 ADA
            + "02"
            + "1a00030d40"; // key 2: fee 0.2 ADA
    assertEquals(expectedBody, HEX.formatHex(tx.body()));
    assertArrayEquals(Blake2b.hash256(HEX.parseHex(expectedBody)), tx.txId());
  }

  @Test
  void send_change_math_is_exact() {
    PaymentTxBuilder.BuiltTx tx =
        PaymentTxBuilder.buildSend(
            List.of(utxo(UTXO_TXID, 0, 10_000_000)), FROM_ADDR, TO_ADDR, 2_000_000, 200_000, SKEY);
    long inputs = 10_000_000;
    long outputs = tx.outputs().stream().mapToLong(o -> o.lovelace()).sum();
    assertEquals(inputs, outputs + tx.fee(), "inputs = outputs + fee");
    assertEquals(2, tx.outputs().size());
    assertEquals(2_000_000, tx.outputs().get(0).lovelace(), "output 0 pays the recipient");
    assertArrayEquals(TO_ADDR, tx.outputs().get(0).address());
    assertEquals(7_800_000, tx.outputs().get(1).lovelace(), "output 1 is the change");
    assertArrayEquals(FROM_ADDR, tx.outputs().get(1).address());
  }

  @Test
  void send_signature_verifies_against_derived_vkey() {
    PaymentTxBuilder.BuiltTx tx =
        PaymentTxBuilder.buildSend(
            List.of(utxo(UTXO_TXID, 0, 10_000_000)), FROM_ADDR, TO_ADDR, 2_000_000, 200_000, SKEY);
    // Decode the witness out of the full tx: [body, {0: [[vkey, sig]]}, true, null].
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
  void send_selects_multiple_inputs_when_needed() {
    List<CoinSelector.Utxo> utxos =
        List.of(
            utxo(filled(32, 0x01), 0, 1_500_000),
            utxo(filled(32, 0x02), 1, 1_000_000),
            utxo(filled(32, 0x03), 2, 900_000));
    PaymentTxBuilder.BuiltTx tx =
        PaymentTxBuilder.buildSend(utxos, FROM_ADDR, TO_ADDR, 2_000_000, 200_000, SKEY);
    // Largest-first: 1.5 + 1.0 covers 2.2; change 0.3.
    assertEquals(2, tx.inputs().size());
    assertEquals(300_000, tx.outputs().get(1).lovelace());
  }

  @Test
  void send_exact_cover_omits_change_output() {
    PaymentTxBuilder.BuiltTx tx =
        PaymentTxBuilder.buildSend(
            List.of(utxo(UTXO_TXID, 0, 2_200_000)), FROM_ADDR, TO_ADDR, 2_000_000, 200_000, SKEY);
    assertEquals(1, tx.outputs().size(), "no zero-lovelace change output");
  }

  @Test
  void send_insufficient_funds_rejected() {
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                PaymentTxBuilder.buildSend(
                    List.of(utxo(UTXO_TXID, 0, 1_000_000)),
                    FROM_ADDR,
                    TO_ADDR,
                    2_000_000,
                    200_000,
                    SKEY));
    assertTrue(e.getMessage().toLowerCase().contains("insufficient"), e.getMessage());
  }

  @Test
  void send_key_not_owning_from_address_rejected() {
    byte[] otherAddr = enterpriseAddr(filled(28, 0x42));
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                PaymentTxBuilder.buildSend(
                    List.of(new CoinSelector.Utxo(UTXO_TXID, 0, 10_000_000, otherAddr)),
                    otherAddr,
                    TO_ADDR,
                    2_000_000,
                    200_000,
                    SKEY));
    assertTrue(e.getMessage().contains("does not own"), e.getMessage());
  }

  // --- braid ---

  @Test
  void braid_links_each_tx_to_previous_output_zero() {
    List<PaymentTxBuilder.BuiltTx> chain =
        PaymentTxBuilder.buildBraid(
            List.of(utxo(UTXO_TXID, 3, 100_000_000)), FROM_ADDR, 4, 2_000_000, 200_000, SKEY);
    assertEquals(4, chain.size());
    // tx_1 spends the given UTxO (the largest — here the only one).
    assertArrayEquals(UTXO_TXID, chain.get(0).inputs().get(0).txId());
    assertEquals(3, chain.get(0).inputs().get(0).index());
    // tx_i spends tx_{i-1}#0.
    for (int i = 1; i < chain.size(); i++) {
      assertEquals(1, chain.get(i).inputs().size());
      assertArrayEquals(
          chain.get(i - 1).txId(),
          chain.get(i).inputs().get(0).txId(),
          "tx_" + (i + 1) + " must spend tx_" + i + "'s id");
      assertEquals(0, chain.get(i).inputs().get(0).index(), "…at output index 0");
    }
  }

  @Test
  void braid_txids_are_distinct_and_values_step_down() {
    List<PaymentTxBuilder.BuiltTx> chain =
        PaymentTxBuilder.buildBraid(
            List.of(utxo(UTXO_TXID, 0, 100_000_000)), FROM_ADDR, 4, 2_000_000, 200_000, SKEY);
    Set<String> txids = new HashSet<>();
    long expectedChain = 100_000_000;
    for (PaymentTxBuilder.BuiltTx tx : chain) {
      assertTrue(txids.add(HEX.formatHex(tx.txId())), "txids must be distinct");
      expectedChain -= 2_000_000 + 200_000;
      // Output 0 carries the chain remainder (spent by the next tx); output 1 the self-payment.
      assertEquals(expectedChain, tx.outputs().get(0).lovelace());
      assertArrayEquals(FROM_ADDR, tx.outputs().get(0).address());
      assertEquals(2_000_000, tx.outputs().get(1).lovelace());
      assertArrayEquals(FROM_ADDR, tx.outputs().get(1).address());
      assertEquals(200_000, tx.fee());
    }
  }

  @Test
  void braid_starts_from_largest_utxo() {
    List<CoinSelector.Utxo> utxos =
        List.of(
            utxo(filled(32, 0x01), 0, 20_000_000),
            utxo(filled(32, 0x02), 1, 90_000_000),
            utxo(filled(32, 0x03), 2, 50_000_000));
    List<PaymentTxBuilder.BuiltTx> chain =
        PaymentTxBuilder.buildBraid(utxos, FROM_ADDR, 2, 2_000_000, 200_000, SKEY);
    assertArrayEquals(filled(32, 0x02), chain.get(0).inputs().get(0).txId());
    assertEquals(1, chain.get(0).inputs().get(0).index());
  }

  @Test
  void braid_that_runs_dry_is_rejected_up_front() {
    // 5 ADA cannot fund 4 hops of (2 + 0.2) ADA = 8.8 ADA + the 1-ADA chain floor.
    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                PaymentTxBuilder.buildBraid(
                    List.of(utxo(UTXO_TXID, 0, 5_000_000)),
                    FROM_ADDR,
                    4,
                    2_000_000,
                    200_000,
                    SKEY));
    assertTrue(e.getMessage().contains("chain"), e.getMessage());
  }

  @Test
  void braid_key_not_owning_address_rejected() {
    byte[] otherAddr = enterpriseAddr(filled(28, 0x42));
    assertThrows(
        IllegalStateException.class,
        () ->
            PaymentTxBuilder.buildBraid(
                List.of(new CoinSelector.Utxo(UTXO_TXID, 0, 100_000_000, otherAddr)),
                otherAddr,
                2,
                2_000_000,
                200_000,
                SKEY));
  }

  @Test
  void braid_with_no_utxo_rejected() {
    assertThrows(
        IllegalStateException.class,
        () -> PaymentTxBuilder.buildBraid(List.of(), FROM_ADDR, 2, 2_000_000, 200_000, SKEY));
  }

  // --- flood (manual fee) ---

  @Test
  void floodHop_output_shape_is_fixed_amount_then_remainder() {
    var maybeTx =
        PaymentTxBuilder.buildFloodHop(
            utxo(UTXO_TXID, 0, 10_000_000), FROM_ADDR, 2_000_000, 200_000, SKEY);
    assertTrue(maybeTx.isPresent());
    PaymentTxBuilder.BuiltTx tx = maybeTx.get();
    assertEquals(2, tx.outputs().size());
    assertEquals(2_000_000, tx.outputs().get(0).lovelace(), "output 0 is the self-payment");
    assertArrayEquals(FROM_ADDR, tx.outputs().get(0).address());
    assertEquals(7_800_000, tx.outputs().get(1).lovelace(), "output 1 is the chain remainder");
    assertArrayEquals(FROM_ADDR, tx.outputs().get(1).address());
    assertEquals(200_000, tx.fee());
  }

  @Test
  void floodHop_chains_across_repeated_calls_without_requery() {
    // Simulate flood's own loop: each hop spends the PREVIOUS hop's output 1 (the remainder), never
    // re-querying a node — exactly the forward-chaining WalletCliMain.flood relies on.
    CoinSelector.Utxo working = utxo(UTXO_TXID, 3, 100_000_000);
    Set<String> txids = new HashSet<>();
    for (int i = 0; i < 5; i++) {
      var maybeTx = PaymentTxBuilder.buildFloodHop(working, FROM_ADDR, 2_000_000, 200_000, SKEY);
      assertTrue(maybeTx.isPresent(), "hop " + i + " must still be funded");
      PaymentTxBuilder.BuiltTx tx = maybeTx.get();
      assertTrue(txids.add(HEX.formatHex(tx.txId())), "txids must be distinct");
      if (i == 0) {
        assertArrayEquals(UTXO_TXID, tx.inputs().get(0).txId());
        assertEquals(3, tx.inputs().get(0).index());
      } else {
        assertArrayEquals(
            working.txId(),
            tx.inputs().get(0).txId(),
            "hop " + i + " must spend the prior remainder");
        assertEquals(1, tx.inputs().get(0).index(), "…at output index 1");
      }
      working = new CoinSelector.Utxo(tx.txId(), 1, tx.outputs().get(1).lovelace(), FROM_ADDR);
    }
    assertEquals(100_000_000 - 5 * (2_000_000 + 200_000), working.lovelace());
  }

  @Test
  void floodHop_exhaustion_returns_empty_not_an_exception() {
    // Only 1 ADA available; amount + fee + the 1-ADA chain floor cannot be covered.
    var maybeTx =
        PaymentTxBuilder.buildFloodHop(
            utxo(UTXO_TXID, 0, 1_000_000), FROM_ADDR, 2_000_000, 200_000, SKEY);
    assertTrue(maybeTx.isEmpty(), "an exhausted UTxO must report Optional.empty(), not throw");
  }

  @Test
  void floodHop_manual_fee_is_applied_verbatim() {
    var maybeTx =
        PaymentTxBuilder.buildFloodHop(
            utxo(UTXO_TXID, 0, 10_000_000), FROM_ADDR, 2_000_000, 555_000, SKEY);
    assertEquals(555_000, maybeTx.orElseThrow().fee());
  }

  // --- flood roll-forward (manual fee, P1: non-siphoning fuel) ---

  @Test
  void floodRollHop_single_output_conserves_value() {
    // Unlike buildFloodHop's [amount, remainder] pair, a roll-forward hop has exactly ONE output:
    // the whole input minus the fee. input == output + fee must hold exactly.
    var maybeTx =
        PaymentTxBuilder.buildFloodRollHop(
            utxo(UTXO_TXID, 0, 10_000_000), FROM_ADDR, 200_000, SKEY);
    assertTrue(maybeTx.isPresent());
    PaymentTxBuilder.BuiltTx tx = maybeTx.get();
    assertEquals(1, tx.outputs().size(), "roll-forward hop has exactly one output");
    assertEquals(9_800_000, tx.outputs().get(0).lovelace());
    assertArrayEquals(FROM_ADDR, tx.outputs().get(0).address());
    assertEquals(200_000, tx.fee());
    assertEquals(
        10_000_000,
        tx.outputs().get(0).lovelace() + tx.fee(),
        "value conservation: input == output + fee");
  }

  @Test
  void floodRollHop_chains_off_output_zero_and_burns_only_the_fee() {
    // Simulate flood --roll-forward's own loop: each hop spends the PREVIOUS hop's output 0 (the
    // sole rolling remainder — never index 1, unlike buildFloodHop).
    CoinSelector.Utxo working = utxo(UTXO_TXID, 3, 100_000_000);
    Set<String> txids = new HashSet<>();
    for (int i = 0; i < 5; i++) {
      var maybeTx = PaymentTxBuilder.buildFloodRollHop(working, FROM_ADDR, 200_000, SKEY);
      assertTrue(maybeTx.isPresent(), "hop " + i + " must still be funded");
      PaymentTxBuilder.BuiltTx tx = maybeTx.get();
      assertTrue(txids.add(HEX.formatHex(tx.txId())), "txids must be distinct");
      if (i == 0) {
        assertArrayEquals(UTXO_TXID, tx.inputs().get(0).txId());
        assertEquals(3, tx.inputs().get(0).index());
      } else {
        assertArrayEquals(
            working.txId(), tx.inputs().get(0).txId(), "hop " + i + " must spend the prior output");
        assertEquals(0, tx.inputs().get(0).index(), "roll-forward always chains off output 0");
      }
      working = new CoinSelector.Utxo(tx.txId(), 0, tx.outputs().get(0).lovelace(), FROM_ADDR);
    }
    // Fuel math: 5 hops burn 5*fee only — NOT 5*(amount+fee) as buildFloodHop would.
    assertEquals(100_000_000 - 5 * 200_000, working.lovelace());
  }

  @Test
  void floodRollHop_exhaustion_returns_empty_not_an_exception() {
    // 900k lovelace minus the 200k fee leaves 700k, below the 1-ADA MIN_CHAIN_LOVELACE floor.
    var maybeTx =
        PaymentTxBuilder.buildFloodRollHop(utxo(UTXO_TXID, 0, 900_000), FROM_ADDR, 200_000, SKEY);
    assertTrue(maybeTx.isEmpty(), "a remainder below the chain floor must report empty, not throw");
  }

  @Test
  void floodRollHop_manual_fee_is_applied_verbatim() {
    var maybeTx =
        PaymentTxBuilder.buildFloodRollHop(
            utxo(UTXO_TXID, 0, 10_000_000), FROM_ADDR, 555_000, SKEY);
    assertEquals(555_000, maybeTx.orElseThrow().fee());
  }

  @Test
  void floodRollHop_burns_far_less_fuel_per_hop_than_the_siphoning_buildFloodHop() {
    // The root-cause regression proof: for the SAME starting UTxO, fee, and (would-be) amount, the
    // roll-forward hop's remainder is amount-lovelace larger than buildFloodHop's — i.e. the old
    // shape siphons `amount` into a dead output the chain never re-spends, this one doesn't.
    long fee = 200_000;
    long amount = 2_000_000;
    CoinSelector.Utxo start = utxo(UTXO_TXID, 0, 10_000_000);

    long rollRemainder =
        PaymentTxBuilder.buildFloodRollHop(start, FROM_ADDR, fee, SKEY)
            .orElseThrow()
            .outputs()
            .get(0)
            .lovelace();
    long siphonRemainder =
        PaymentTxBuilder.buildFloodHop(start, FROM_ADDR, amount, fee, SKEY)
            .orElseThrow()
            .outputs()
            .get(1)
            .lovelace();

    assertEquals(start.lovelace() - fee, rollRemainder, "roll-forward burns only the fee");
    assertEquals(
        start.lovelace() - amount - fee, siphonRemainder, "the old shape also burns `amount`");
    assertEquals(
        amount,
        rollRemainder - siphonRemainder,
        "roll-forward preserves exactly `amount` more value per hop");
  }
}
