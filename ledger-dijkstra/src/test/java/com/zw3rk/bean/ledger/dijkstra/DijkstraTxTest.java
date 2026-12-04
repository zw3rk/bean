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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosPopDst;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Decoding Dijkstra-era standalone transactions ({@code [body, wits, aux/nil]} — no top-level
 * is_valid). The body keys 0-22 are byte-identical to Conway and are decoded by reusing {@link
 * com.zw3rk.bean.ledger.conway.ConwayTx}; the tests assert the Dijkstra phase-1 delta:
 *
 * <ul>
 *   <li>a Conway-shaped (keys 0-22) Dijkstra tx decodes correctly (txid/inputs/outputs/fee);
 *   <li>the new body keys 14 (guards) / 23 (sub_transactions) / 25 (direct_deposits) / 26
 *       (account_balance_intervals) decode without loss;
 *   <li>certificate tags 0 and 1 (deposit-free reg/dereg, removed in Dijkstra) are <b>rejected</b>;
 *   <li>a malformed/truncated tx throws.
 * </ul>
 */
final class DijkstraTxTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway-compatible tx_body {0: set[input], 1: [output], 2: fee} (keys 0-22 are unchanged). */
  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0) // inputs
        .writeTag(258) // set
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2) // fee
        .writeUInt(fee)
        .toByteArray();
  }

  /** Wrap a body + (empty) witness set + nil aux into the 3-element Dijkstra transaction. */
  private static byte[] standaloneTx(byte[] rawBody) {
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  @Test
  void decodesAConwayShapedDijkstraTransaction() {
    // A Dijkstra standalone tx whose body uses only the Conway-identical keys 0-22 must decode by
    // reusing the Conway body decode: the txid (Blake2b-256 of the EXACT body bytes), the input,
    // the output, and the fee all match.
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] rawBody = conwayShapedBody(inputTxId, 7, address, 1_000_000, 170_000);
    byte[] tx = standaloneTx(rawBody);

    DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(tx);
    assertTrue(d.valid(), "a Dijkstra standalone tx has no is_valid -> defaults to valid");
    assertArrayEquals(rawBody, d.rawBody(), "raw body preserved verbatim (byte-exact)");
    assertNull(d.rawAuxiliaryData(), "auxiliary_data is nil");

    DijkstraTransaction body = d.body();
    assertArrayEquals(
        Blake2b.hash256(rawBody), body.txId(), "txid is Blake2b-256 of the EXACT body bytes");
    assertEquals(1, body.inputs().size());
    assertArrayEquals(inputTxId, body.inputs().get(0).txId());
    assertEquals(7, body.inputs().get(0).index());
    assertEquals(1, body.outputs().size());
    assertArrayEquals(address, body.outputs().get(0).address());
    assertEquals(1_000_000, body.outputs().get(0).value().coin());
    assertEquals(170_000, body.fee());
  }

  @Test
  void decodesNewBodyKeysWithoutLoss() {
    // The Dijkstra delta adds four body keys Conway has no notion of: 14 guards, 23
    // sub_transactions,
    // 25 direct_deposits, 26 account_balance_intervals. For this increment it is enough to
    // decode-and-PRESERVE them (raw CBOR), so a real Dijkstra tx round-trips and they are available
    // to the validator increment. Conway's strict decoder would reject keys 23/25/26 (unknown key)
    // and mis-read key 14 (Conway required_signers) -> the Dijkstra decoder must own these keys.
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] guardKeyhash = filled(28, 0x14);
    byte[] depositAccount = filled(29, 0xE0);
    byte[] intervalCred = filled(28, 0x1A);

    // body { 0: inputs, 1: outputs, 2: fee, 14: guards (nonempty_set<addr_keyhash>),
    //        23: sub_transactions (nonempty_oset<sub_transaction>),
    //        25: direct_deposits ({reward_account => coin}),
    //        26: account_balance_intervals ({credential => [lo, hi]}) }
    byte[] subTxBody =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0) // sub-tx inputs
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0xCD))
            .writeUInt(0)
            .writeUInt(1) // sub-tx outputs (empty)
            .writeArrayHeader(0)
            .toByteArray();
    byte[] subTx =
        new CborWriter()
            .writeArrayHeader(3) // sub_transaction = [sub_transaction_body, wits, aux/nil]
            .writeEncoded(subTxBody)
            .writeMapHeader(0) // wits
            .writeNull() // aux
            .toByteArray();

    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(7)
            .writeUInt(0) // inputs
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .writeUInt(14) // guards = nonempty_set<addr_keyhash>
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(guardKeyhash)
            .writeUInt(23) // sub_transactions = nonempty_oset<sub_transaction>
            .writeTag(258)
            .writeArrayHeader(1)
            .writeEncoded(subTx)
            .writeUInt(25) // direct_deposits = { reward_account => coin }
            .writeMapHeader(1)
            .writeBytes(depositAccount)
            .writeUInt(2_000_000)
            .writeUInt(26) // account_balance_intervals = { credential => account_balance_interval }
            .writeMapHeader(1)
            .writeArrayHeader(2) // credential = [type, hash]
            .writeUInt(0)
            .writeBytes(intervalCred)
            .writeArrayHeader(2) // [inclusive_lower_bound, exclusive_upper_bound]
            .writeUInt(5_000_000)
            .writeNull()
            .toByteArray();

    byte[] tx = standaloneTx(rawBody);
    DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(tx);
    DijkstraTransaction body = d.body();

    // txid is over the EXACT original body bytes (incl. the new keys) — not a re-encoded subset.
    assertArrayEquals(Blake2b.hash256(rawBody), body.txId());
    // the Conway-shared fields still decode through the reused path
    assertEquals(1, body.inputs().size());
    assertEquals(170_000, body.fee());

    // the four new keys are preserved as raw CBOR (no loss)
    assertTrue(body.guards().isPresent(), "guards (key 14) preserved");
    assertTrue(body.subTransactions().isPresent(), "sub_transactions (key 23) preserved");
    assertTrue(body.directDeposits().isPresent(), "direct_deposits (key 25) preserved");
    assertTrue(
        body.accountBalanceIntervals().isPresent(), "account_balance_intervals (key 26) preserved");

    // and they round-trip byte-for-byte: the preserved bytes equal the value CBOR we wrote.
    assertArrayEquals(
        new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(guardKeyhash).toByteArray(),
        body.guards().get());
    assertArrayEquals(
        new CborWriter().writeTag(258).writeArrayHeader(1).writeEncoded(subTx).toByteArray(),
        body.subTransactions().get());
    assertArrayEquals(
        new CborWriter()
            .writeMapHeader(1)
            .writeBytes(depositAccount)
            .writeUInt(2_000_000)
            .toByteArray(),
        body.directDeposits().get());
  }

  @Test
  void preservesGuardsAsCredentialOrderedSet() {
    // guards = nonempty_set<addr_keyhash> / nonempty_oset<credential>. The credential form is
    // [type, hash] pairs, which Conway's required_signers decoder (a plain byte-string set) cannot
    // read. The Dijkstra decoder owns key 14 and preserves either wire form verbatim.
    byte[] cred = filled(28, 0x99);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs (empty)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(14) // guards = nonempty_oset<credential>
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2) // credential = [1, script_hash]
            .writeUInt(1)
            .writeBytes(cred)
            .toByteArray();
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody);
    assertArrayEquals(Blake2b.hash256(rawBody), body.txId());
    assertTrue(body.guards().isPresent());
    assertArrayEquals(
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(cred)
            .toByteArray(),
        body.guards().get());
  }

  @Test
  void decodesGuardsAsKeyHashSet() {
    // guards = nonempty_set<addr_keyhash>: a set of bare 28-byte key-hashes. Each is a KEY-HASH
    // credential (a required vkey witness, per Dijkstra reqSignerHashesTxBodyG). The typed view
    // (DijkstraGuards) normalises it to a list of key-hash Credentials in wire order.
    byte[] kh1 = filled(28, 0x11);
    byte[] kh2 = filled(28, 0x22);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs (empty)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(14) // guards = nonempty_set<addr_keyhash>
            .writeTag(258)
            .writeArrayHeader(2)
            .writeBytes(kh1)
            .writeBytes(kh2)
            .toByteArray();
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody);
    assertTrue(body.guardsDecoded().isPresent());
    DijkstraGuards guards = body.guardsDecoded().get();
    assertEquals(2, guards.keyHashes().size(), "two key-hash guards");
    assertEquals(0, guards.scriptHashes().size(), "no script-hash guards in the keyhash-set form");
    assertArrayEquals(kh1, guards.keyHashes().get(0));
    assertArrayEquals(kh2, guards.keyHashes().get(1));
  }

  @Test
  void decodesGuardsAsCredentialOrderedSet() {
    // guards = nonempty_oset<credential>: [type, hash] pairs, mixing key-hash (type 0) and
    // script-hash (type 1) credentials. A key-hash guard is a required vkey witness; a script-hash
    // guard is a guarding-script need. The typed view partitions them.
    byte[] keyCred = filled(28, 0x33);
    byte[] scriptCred = filled(28, 0x44);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs (empty)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(14) // guards = nonempty_oset<credential>
            .writeTag(258)
            .writeArrayHeader(2)
            .writeArrayHeader(2) // [0, addr_keyhash]
            .writeUInt(0)
            .writeBytes(keyCred)
            .writeArrayHeader(2) // [1, script_hash]
            .writeUInt(1)
            .writeBytes(scriptCred)
            .toByteArray();
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody);
    assertTrue(body.guardsDecoded().isPresent());
    DijkstraGuards guards = body.guardsDecoded().get();
    assertEquals(1, guards.keyHashes().size(), "one key-hash guard");
    assertEquals(1, guards.scriptHashes().size(), "one script-hash guard");
    assertArrayEquals(keyCred, guards.keyHashes().get(0));
    assertArrayEquals(scriptCred, guards.scriptHashes().get(0));
  }

  @Test
  void decodesDirectDepositsTyped() {
    // direct_deposits = {+ reward_account => coin}. The typed view exposes each entry's 29-byte
    // reward account and coin, in wire order, and surfaces the reward-account network (low nibble
    // of
    // the header byte) for the Dijkstra WrongNetworkInDirectDeposit check.
    byte[] account0 = filled(29, 0xE0); // header byte 0xE0 -> network nibble 0
    byte[] account1 = filled(29, 0xE1); // header byte 0xE1 -> network nibble 1
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs (empty)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(0)
            .writeUInt(25) // direct_deposits = { reward_account => coin }
            .writeMapHeader(2)
            .writeBytes(account0)
            .writeUInt(2_000_000)
            .writeBytes(account1)
            .writeUInt(3_000_000)
            .toByteArray();
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody);
    assertTrue(body.directDepositsDecoded().isPresent());
    DirectDeposits dd = body.directDepositsDecoded().get();
    assertEquals(2, dd.entries().size());
    assertArrayEquals(account0, dd.entries().get(0).rewardAccount());
    assertEquals(2_000_000, dd.entries().get(0).coin());
    assertEquals(0, dd.entries().get(0).networkId(), "header low nibble is the network");
    assertArrayEquals(account1, dd.entries().get(1).rewardAccount());
    assertEquals(3_000_000, dd.entries().get(1).coin());
    assertEquals(1, dd.entries().get(1).networkId());
    // network filter: against expected network 0, only account1 is wrong.
    assertEquals(1, dd.wrongNetworkAccounts(0).size());
    assertEquals(
        0, dd.wrongNetworkAccounts(-1).size(), "network check disabled (-1) -> no offenders");
  }

  @Test
  void decodesAccountBalanceIntervalsTyped() {
    // account_balance_intervals = {+ credential => [lower/nil, upper/nil]}. Three interval shapes:
    // both bounds, lower-only, upper-only. The typed view exposes each credential and its bounds.
    byte[] credBoth = filled(28, 0x1A);
    byte[] credLower = filled(28, 0x1B);
    byte[] credUpper = filled(28, 0x1C);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs (empty)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(0)
            .writeUInt(26) // account_balance_intervals
            .writeMapHeader(3)
            // [0, credBoth] -> [1_000_000, 5_000_000)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(credBoth)
            .writeArrayHeader(2)
            .writeUInt(1_000_000)
            .writeUInt(5_000_000)
            // [1, credLower] -> [2_000_000, +inf)   (upper nil)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(credLower)
            .writeArrayHeader(2)
            .writeUInt(2_000_000)
            .writeNull()
            // [0, credUpper] -> (-inf, 9_000_000)   (lower nil)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(credUpper)
            .writeArrayHeader(2)
            .writeNull()
            .writeUInt(9_000_000)
            .toByteArray();
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody);
    assertTrue(body.accountBalanceIntervalsDecoded().isPresent());
    AccountBalanceIntervals abi = body.accountBalanceIntervalsDecoded().get();
    assertEquals(3, abi.entries().size());

    var both = abi.entries().get(0).interval();
    assertEquals(1_000_000, both.inclusiveLowerBound().getAsLong());
    assertEquals(5_000_000, both.exclusiveUpperBound().getAsLong());
    assertTrue(both.contains(1_000_000), "lower bound is inclusive");
    assertTrue(!both.contains(5_000_000), "upper bound is exclusive");

    var lowerOnly = abi.entries().get(1).interval();
    assertTrue(lowerOnly.inclusiveLowerBound().isPresent());
    assertTrue(lowerOnly.exclusiveUpperBound().isEmpty());

    var upperOnly = abi.entries().get(2).interval();
    assertTrue(upperOnly.inclusiveLowerBound().isEmpty());
    assertTrue(upperOnly.exclusiveUpperBound().isPresent());
  }

  @Test
  void rejectsAccountBalanceIntervalWithBothBoundsNil() {
    // account_balance_interval = [lower/nil, upper/nil] with the upstream invariant "Both interval
    // bounds cannot be nil." (Dijkstra Scripts.hs DecCBOR). A [nil, nil] interval is malformed.
    byte[] cred = filled(28, 0x1A);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(0)
            .writeUInt(26)
            .writeMapHeader(1)
            .writeArrayHeader(2) // credential
            .writeUInt(0)
            .writeBytes(cred)
            .writeArrayHeader(2) // [nil, nil] — FORBIDDEN
            .writeNull()
            .writeNull()
            .toByteArray();
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody);
    // preserved raw fine; the typed decode is where the both-nil invariant is enforced.
    assertThrows(IllegalStateException.class, body::accountBalanceIntervalsDecoded);
  }

  @Test
  void rejectsCertificateTagZero() {
    // Dijkstra removed the deposit-free stake_registration (tag 0). Conway ACCEPTS it; the Dijkstra
    // decode must reject it (the era delta) so bean never admits a tx the Dijkstra network rejects.
    byte[] keyhash = filled(28, 0xAA);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(4) // certificates = [ stake_registration(0, [0, keyhash]) ]
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0) // tag 0 — removed in Dijkstra
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(keyhash)
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeBody(rawBody));
  }

  @Test
  void rejectsCertificateTagOne() {
    // Dijkstra removed the deposit-free stake_deregistration (tag 1). Conway ACCEPTS it; reject it.
    byte[] keyhash = filled(28, 0xBB);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(4) // certificates = [ stake_deregistration(1, [0, keyhash]) ]
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1) // tag 1 — removed in Dijkstra
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(keyhash)
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeBody(rawBody));
  }

  @Test
  void acceptsSurvivingCertificateTag() {
    // The surviving certificate tags (2-4, 7-18) have the same wire shape as Conway and decode via
    // the reused path. A reg_cert (tag 7, with explicit deposit) is accepted.
    byte[] keyhash = filled(28, 0xAA);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(4) // certificates = [ reg_cert(7, [0, keyhash], 2_000_000) ]
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(7)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(keyhash)
            .writeUInt(2_000_000)
            .toByteArray();
    DijkstraTransaction body = DijkstraTx.decodeBody(rawBody);
    assertEquals(2_000_000, body.certificates().explicitDeposits());
  }

  @Test
  void rejectsTrailingBytesAfterTransaction() {
    // Like Conway's standalone decode, a Dijkstra tx is decoded with no leftover bytes tolerated.
    byte[] rawBody =
        conwayShapedBody(
            filled(32, 0xAB),
            0,
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
            1_000_000,
            170_000);
    byte[] tx = standaloneTx(rawBody);
    byte[] withTrailer = Arrays.copyOf(tx, tx.length + 1); // one extra byte
    assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(withTrailer));
  }

  @Test
  void rejectsTruncatedTransaction() {
    // A truncated transaction (the body header promises more than the bytes carry) must throw.
    byte[] rawBody =
        conwayShapedBody(
            filled(32, 0xAB),
            0,
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
            1_000_000,
            170_000);
    byte[] tx = standaloneTx(rawBody);
    byte[] truncated = Arrays.copyOf(tx, tx.length - 5);
    assertThrows(RuntimeException.class, () -> DijkstraTx.decodeTransaction(truncated));
  }

  /** Load a binary test resource from the classpath. */
  private static byte[] resource(String path) {
    try (var in = DijkstraTxTest.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource " + path);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @Test
  void decodesUpstreamGoldenTransaction() {
    // Authoritative positive vector: the Dijkstra golden tx ported from
    // input-output-hk/cardano-ledger @ 9edd1c664 (eras/dijkstra/impl/golden/tx.cbor, Apache-2.0;
    // byte-identical to the earlier 29c7e30 pin — same sha-256, the tx grammar is stable). It
    // is the 3-element standalone form whose body exercises EVERY Dijkstra body key (0-26, incl.
    // the
    // new 14 guards / 23 sub_transactions / 25 direct_deposits / 26 account_balance_intervals) and
    // 16 certificates spanning the surviving tags (2,3,4,7,8,9,10,11,14,15,16,17,18 — none of the
    // removed 0/1). Reference values were computed independently (Python blake2b over the body).
    byte[] tx = resource("/golden/dijkstra-tx.cbor");
    DijkstraTx.DecodedTransaction d =
        DijkstraTx.decodeTransaction(tx, com.zw3rk.bean.ledger.conway.LeiosPrototype.W42);
    DijkstraTransaction body = d.body();

    assertTrue(d.valid(), "a Dijkstra standalone tx defaults to valid");
    assertEquals(
        "a00370a1a00993575cb067a1f89b0693ae27fbe1ae158c1f7f7026b5a8faee6b",
        HexFormat.of().formatHex(body.txId()),
        "txid = Blake2b-256 of the golden body bytes (independent reference)");
    // the txid is over the EXACT original body bytes (carrying the Dijkstra keys), not a
    // re-encoding
    assertArrayEquals(Blake2b.hash256(d.rawBody()), body.txId());

    assertEquals(3, body.fee(), "fee decoded through the reused Conway path");
    assertEquals(1, body.inputs().size());
    assertEquals(
        "ee155ace9c40292074cb6aff8c9ccdd273c81648ff1149ef36bcea6ebb8a3e25",
        HexFormat.of().formatHex(body.inputs().get(0).txId()));
    assertEquals(0, body.inputs().get(0).index());
    assertEquals(11, body.outputs().size());

    // 16 certificates decoded via the reused Conway cert path (tags 0/1 absent — none rejected).
    assertEquals(16, body.certificates().certs().size());

    // the four new Dijkstra keys are present and preserved (no loss).
    assertTrue(body.guards().isPresent(), "guards (key 14) present in the golden");
    assertTrue(body.subTransactions().isPresent(), "sub_transactions (key 23) present");
    assertTrue(body.directDeposits().isPresent(), "direct_deposits (key 25) present");
    assertTrue(
        body.accountBalanceIntervals().isPresent(), "account_balance_intervals (key 26) present");

    // the golden's witness set carries the Dijkstra `guarding` redeemer (tag 6), which the W42
    // decoder types — so the TYPED witness set is present, and the verbatim bytes are always
    // preserved.
    assertTrue(
        d.witnessSet().isPresent(),
        "the golden's guarding redeemer (tag 6) is typed by the W42 witness decoder");
    assertTrue(d.rawWitnessSet().length > 0, "raw witness set preserved verbatim");
    // recognition names the exact novelty in the golden's witness set: the guarding redeemer
    // (redeemer_tag 6). This pins recognition against real upstream bytes, not just synthetic ones.
    assertEquals(
        DijkstraWitnessSet.Novelty.GUARDING_REDEEMER,
        DijkstraWitnessSet.recognise(d.rawWitnessSet()),
        "the golden carries a guarding redeemer (redeemer_tag 6)");
  }

  @Test
  void decodesUpstreamGoldenW49Transaction() {
    // Authoritative positive vector: the Dijkstra golden tx at cardano-ledger cf400247
    // (eras/dijkstra/impl/golden/tx.cbor, vendored byte-identical at
    // /golden/dijkstra-tx-w49.cbor — see PinnedCddlW49DriftTest). It is the same 3-element
    // standalone form, decoded here under W49: the envelope is unchanged between the generations.
    // Reference values were computed independently (Python CBOR walk + blake2b over the body).
    byte[] tx = resource("/golden/dijkstra-tx-w49.cbor");
    // The bls_key slot gate reads the armed process generation
    // (PoolParameters.requireWellFormedLeiosKeyForActiveGeneration), and the sub-transactions
    // decode lazily under it too: stay armed for the whole test, then reset so the W42 tests in
    // this class keep their generation.
    LeiosPrototype.arm(LeiosPrototype.W49);
    try {
      DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W49);
      DijkstraTransaction body = d.body();

      assertTrue(d.valid(), "a Dijkstra standalone tx defaults to valid");
      assertEquals(
          "10755b35d35bbec1b4a3aa5663dc7d70d1099027eac6c71af90480810767f1f7",
          HexFormat.of().formatHex(body.txId()),
          "txid = Blake2b-256 of the golden body bytes (independent reference)");
      assertArrayEquals(Blake2b.hash256(d.rawBody()), body.txId());

      assertEquals(3, body.fee(), "fee decoded through the reused Conway path");
      assertEquals(1, body.inputs().size());
      assertEquals(11, body.outputs().size());
      assertEquals(17, body.certificates().certs().size());

      // No tag-19 certificate survives on the leios-main line (cardano-ledger #6290 moved the BLS
      // key into pool_params): the golden carries none, and the W49 decoder would refuse one.
      assertTrue(
          body.certificates().certs().stream().noneMatch(Cert.LeiosKeyRegister.class::isInstance),
          "no bls_key_registration_cert on W49");

      // A pool registration that carries a key carries the UNCOMPRESSED slot (dijkstra.cddl:488,
      // cardano-ledger #6290): [bls_pubkey192, bls_possession_proof96]. The golden's first pool
      // registers keyless (the 10-element form stays legal); the second carries the slot — and so
      // does one sub-transaction's pool registration.
      List<Cert.PoolRegister> pools =
          body.certificates().certs().stream()
              .filter(Cert.PoolRegister.class::isInstance)
              .map(Cert.PoolRegister.class::cast)
              .toList();
      assertEquals(2, pools.size(), "the golden registers two pools");
      assertEquals(1, pools.stream().filter(p -> p.leiosKeySlot().isPresent()).count());
      for (Cert.PoolRegister pool : pools) {
        pool.leiosKeySlot().ifPresent(DijkstraTxTest::requireUncompressedBlsSlot);
      }
      List<Cert.PoolRegister> subPools =
          body.subTransactionsDecoded().orElseThrow().stream()
              .flatMap(sub -> sub.body().certificates().certs().stream())
              .filter(Cert.PoolRegister.class::isInstance)
              .map(Cert.PoolRegister.class::cast)
              .toList();
      assertEquals(
          1,
          subPools.stream().filter(p -> p.leiosKeySlot().isPresent()).count(),
          "one sub-transaction pool carries a bls_key slot");
      for (Cert.PoolRegister pool : subPools) {
        pool.leiosKeySlot().ifPresent(DijkstraTxTest::requireUncompressedBlsSlot);
      }
    } finally {
      LeiosPrototype.resetForTesting();
    }
  }

  /** The W49 {@code bls_key} slot shape: {@code [bstr192, bstr96]} (dijkstra.cddl:488). */
  private static void requireUncompressedBlsSlot(byte[] slot) {
    CborReader r = new CborReader(MemorySegment.ofArray(slot));
    assertEquals(2, r.readArrayHeader(), "the bls_key slot is a pair");
    assertEquals(
        192, r.readByteString().toArray(ValueLayout.JAVA_BYTE).length, "uncompressed G2 key");
    assertEquals(
        96, r.readByteString().toArray(ValueLayout.JAVA_BYTE).length, "uncompressed G1 proof");
  }

  @Test
  void verifiesUpstreamGoldenW49ProofsOfPossession() {
    // Cross-implementation golden: the slots in dijkstra-tx-w49.cbor were created by the Haskell
    // node (cardano-ledger cf400247, eras/dijkstra/impl/golden/tx.cbor) — this is the one W49
    // proof test that does not round-trip bean's own bytes. Both slotted registrations (one
    // top-level, one in the sub-transaction) must verify under bean's backend and the W49 PoP
    // tag, or bean would drop the network's seats to keyless.
    byte[] tx = resource("/golden/dijkstra-tx-w49.cbor");
    LeiosPrototype.arm(LeiosPrototype.W49);
    try {
      DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(tx, LeiosPrototype.W49);
      DijkstraTransaction body = d.body();
      List<byte[]> slots =
          body.certificates().certs().stream()
              .filter(Cert.PoolRegister.class::isInstance)
              .map(Cert.PoolRegister.class::cast)
              .flatMap(p -> p.leiosKeySlot().stream())
              .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
      body.subTransactionsDecoded()
          .orElseThrow()
          .forEach(
              sub ->
                  sub.body().certificates().certs().stream()
                      .filter(Cert.PoolRegister.class::isInstance)
                      .map(Cert.PoolRegister.class::cast)
                      .flatMap(p -> p.leiosKeySlot().stream())
                      .forEach(slots::add));
      assertEquals(2, slots.size(), "the golden slots two pool registrations");
      for (byte[] slot : slots) {
        byte[][] keyAndProof = splitBlsSlot(slot);
        assertTrue(
            BlsVote.verifyPossessionProofW49(
                keyAndProof[0], keyAndProof[1], LeiosPopDst.forPrototype(LeiosPrototype.W49)),
            "the Haskell-created proof verifies under bean's backend");
      }
    } finally {
      LeiosPrototype.resetForTesting();
    }
  }

  /** Split a {@code [bstr192, bstr96]} slot into its key and proof halves. */
  private static byte[][] splitBlsSlot(byte[] slot) {
    CborReader r = new CborReader(MemorySegment.ofArray(slot));
    assertEquals(2, r.readArrayHeader(), "the bls_key slot is a pair");
    return new byte[][] {
      r.readByteString().toArray(ValueLayout.JAVA_BYTE),
      r.readByteString().toArray(ValueLayout.JAVA_BYTE)
    };
  }

  @Test
  void decodesGoldenSubTransaction() {
    // The golden's parent carries one sub_transaction (body key 23). It must now decode through the
    // typed SubTransaction path (increment 3): the sub_transaction_body is the strict subset
    // (no fee, no collateral, no nesting) and carries required_top_level_guards (key 24), which the
    // top-level body never has — the reused DijkstraTx.decodeBody owns key 24 too. Its
    // direct_deposits/account_balance_intervals (keys 25/26) are preserved (validation of them is a
    // later increment), so the DECODE reaches deeper than the former assert-absent.
    byte[] tx = resource("/golden/dijkstra-tx.cbor");
    DijkstraTransaction body =
        DijkstraTx.decodeTransaction(tx, com.zw3rk.bean.ledger.conway.LeiosPrototype.W42).body();
    assertTrue(body.subTransactionsDecoded().isPresent(), "golden carries sub_transactions");
    var subs = body.subTransactionsDecoded().get();
    assertEquals(1, subs.size(), "golden has exactly one sub_transaction");
    SubTransaction sub = subs.get(0);
    // the sub-tx body is the strict subset: inputs (0) present, NO fee (key 2 absent -> fee 0).
    assertEquals(0, sub.body().fee(), "a sub_transaction_body carries no fee");
    assertTrue(
        sub.body().requiredTopLevelGuards().isPresent(),
        "the golden's sub-tx carries required_top_level_guards (key 24)");
    // the sub-tx's body id is Blake2b-256 of its OWN sub_transaction_body bytes.
    assertArrayEquals(Blake2b.hash256(sub.rawBody()), sub.body().txId());
  }

  @Test
  void decodesRequiredTopLevelGuardsTyped() {
    // required_top_level_guards = {+ credential => plutus_data/nil} (sub_transaction_body key 24).
    // The typed view exposes each credential and its datum (Optional, empty for nil), and surfaces
    // the SubMalformedGuardDatums offenders (a key-hash credential with a non-nil datum).
    byte[] keyHashCred = filled(28, 0x24); // [0, addr_keyhash] — key-hash credential
    byte[] scriptCred = filled(28, 0x42); // [1, script_hash] — script credential
    // a sub_transaction_body {0: inputs, 1: outputs, 24: required_top_level_guards}
    byte[] subBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1)
            .writeArrayHeader(0) // outputs
            .writeUInt(24) // required_top_level_guards
            .writeMapHeader(2)
            .writeArrayHeader(2) // credential = [0, key-hash] -> nil datum (well-formed)
            .writeUInt(0)
            .writeBytes(keyHashCred)
            .writeNull()
            .writeArrayHeader(
                2) // credential = [1, script-hash] -> a datum (deferred: native/Plutus)
            .writeUInt(1)
            .writeBytes(scriptCred)
            .writeUInt(7) // plutus_data placeholder (a big_int)
            .toByteArray();
    DijkstraTransaction body = DijkstraTx.decodeBody(subBody, true);
    assertTrue(body.requiredTopLevelGuardsDecoded().isPresent());
    RequiredTopLevelGuards g = body.requiredTopLevelGuardsDecoded().get();
    assertEquals(2, g.entries().size());
    assertTrue(g.entries().get(0).datum().isEmpty(), "key-hash entry carries nil datum");
    assertTrue(g.entries().get(1).datum().isPresent(), "script entry carries a datum");
    // the key-hash entry is well-formed (nil datum), so there are no SubMalformedGuardDatums.
    assertEquals(0, g.malformedKeyHashGuardDatums().size());
  }

  @Test
  void rejectsSubTransactionBodyCarryingFee() {
    // A sub_transaction_body is a strict subset that NEVER carries a fee (key 2) — the fee is the
    // parent's, accounted at the aggregate. A sub-tx body with a fee is rejected at decode so bean
    // never admits a hierarchy the Dijkstra network rejects.
    byte[] subBodyWithFee =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1)
            .writeArrayHeader(0) // outputs
            .writeUInt(2)
            .writeUInt(170_000) // fee — FORBIDDEN in a sub_transaction_body
            .toByteArray();
    byte[] subTx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(subBodyWithFee)
            .writeMapHeader(0)
            .writeNull()
            .toByteArray();
    byte[] subTxSet =
        new CborWriter().writeTag(258).writeArrayHeader(1).writeEncoded(subTx).toByteArray();
    assertThrows(IllegalStateException.class, () -> SubTransaction.decodeOrderedSet(subTxSet));
  }

  @Test
  void rejectsNestedSubTransaction() {
    // A sub_transaction_body must NOT carry nested sub_transactions (key 23) — the CDDL forbids
    // nesting. Reject it at decode.
    byte[] innerSubTx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(0) // a minimal inner sub_transaction_body {0: []}
            .writeMapHeader(0)
            .writeNull()
            .toByteArray();
    byte[] nestedSubBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1)
            .writeArrayHeader(0) // outputs
            .writeUInt(23) // nested sub_transactions — FORBIDDEN
            .writeTag(258)
            .writeArrayHeader(1)
            .writeEncoded(innerSubTx)
            .toByteArray();
    byte[] subTx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(nestedSubBody)
            .writeMapHeader(0)
            .writeNull()
            .toByteArray();
    byte[] subTxSet =
        new CborWriter().writeTag(258).writeArrayHeader(1).writeEncoded(subTx).toByteArray();
    assertThrows(IllegalStateException.class, () -> SubTransaction.decodeOrderedSet(subTxSet));
  }

  @Test
  void acceptsFourElementMempoolFormWithIsValidTrue() {
    // The Dijkstra CDDL admits the incoming mempool tx in TWO shapes (bean #123):
    //   transaction_mempool = transaction
    //                       / [transaction_body, transaction_witness_set, true, auxiliary_data/nil]
    // The 4-element form carries the deprecated is_valid bool (still emitted by a Conway-built
    // cardano-cli); it is admissible when is_valid == true and normalizes to the SAME body/txid as
    // the native 3-element `transaction`. bean must accept it, not reject it as an over-strict
    // gate.
    byte[] rawBody =
        conwayShapedBody(
            filled(32, 0xAB),
            0,
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
            1_000_000,
            170_000);
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] four =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true) // is_valid == true — the mempool-admissible shape
            .writeNull()
            .toByteArray();
    DijkstraTx.DecodedTransaction d = DijkstraTx.decodeTransaction(four);
    assertTrue(d.valid(), "is_valid is normalized to valid=true");
    assertArrayEquals(rawBody, d.rawBody(), "the body is preserved verbatim");
    assertArrayEquals(
        Blake2b.hash256(rawBody), d.body().txId(), "txid = Blake2b-256 of the exact body bytes");
    // it is the same transaction as the native 3-element form (same body, same txid).
    DijkstraTx.DecodedTransaction three = DijkstraTx.decodeTransaction(standaloneTx(rawBody));
    assertArrayEquals(three.body().txId(), d.body().txId(), "3-element and 4-element txids match");
  }

  @Test
  void rejectsFourElementTransactionWithIsValidFalse() {
    // The 4-element is_valid == false shape is NOT in transaction_mempool: an invalid tx is carried
    // only at block level (invalid_transactions), never admitted to the mempool. Reject it, so bean
    // never admits a shape the Dijkstra network rejects at the mempool boundary.
    byte[] rawBody =
        conwayShapedBody(
            filled(32, 0xAB),
            0,
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
            1_000_000,
            170_000);
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(false) // is_valid == false — not admissible
            .writeNull()
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(tx));
  }

  @Test
  void rejectsTransactionArityOutsideThreeOrFour() {
    // Neither `transaction` (3) nor the mempool form (4) — a 5-element array is rejected outright.
    byte[] rawBody =
        conwayShapedBody(
            filled(32, 0xAB),
            0,
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
            1_000_000,
            170_000);
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(5)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true)
            .writeNull()
            .writeNull()
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(tx));
  }

  @Test
  void rejectsFullWidthBodyKeyThatWouldAliasAfterAnIntCast() {
    byte[] aliasedKey =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(0)
            .writeUInt(0x1_0000_0017L) // 2^32 + 23 must not alias sub_transactions key 23
            .writeArrayHeader(0)
            .toByteArray();

    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeBody(aliasedKey));
    assertTrue(ex.getMessage().contains("body key"), ex.getMessage());
  }
}
